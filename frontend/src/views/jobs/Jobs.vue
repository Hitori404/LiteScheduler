<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Copy, Plus, RefreshCw, Search } from 'lucide-vue-next'
import { ElMessage } from 'element-plus'
import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { inspectCron } from '@/utils/cron'
import { formatTime } from '@/utils/time'
import { type Action, type Job, type Cluster, listJobs, size } from './jobs'
import JobDrawer from './JobDrawer.vue'
import RunNow from './RunNow.vue'

const route = useRoute()
const router = useRouter()
const action = ref<Action>()
const saved = ref<Job>()
const running = ref<Job>()
const filters = computed(() => ({
  resourceId: String(route.query.resourceId || ''),
  jobId: String(route.query.jobId || ''), keyword: String(route.query.keyword || ''),
  enabled: String(route.query.enabled || ''), includeBenchmarks: route.query.includeBenchmarks === 'true' || !!route.query.batchId,
  batchId: String(route.query.batchId || ''),
}))
const form = ref({ ...filters.value })
const page = computed(() => Math.max(1, Number(route.query.page) || 1))
const cursors = computed(() => String(route.query.cursors || '').split(',').filter(Boolean))
const hasFilters = computed(() => Object.values(filters.value).some(Boolean))
const { data, loading, error, updatedAt, refresh } = useQuery(
  signal => listJobs(filters.value, page.value, cursors.value.at(-1), signal), 0, () => route.fullPath)
const cluster = useQuery(signal => get<Cluster>('/api/cluster', undefined, signal))
const offline = computed(() => cluster.data.value?.writable === false ||
  (cluster.data.value?.writable == null && cluster.data.value?.instances?.every(i => i.ready === false || i.reachable === false)))
const more = computed(() => data.value && (data.value.total == null ? data.value.items.length === size : page.value * size < data.value.total))

watch(() => route.fullPath, () => {
  form.value = { ...filters.value }
  if (typeof route.query.cron === 'string') {
    action.value = { mode: 'create', cron: route.query.cron }
    void router.replace({ path: '/jobs', query: { ...route.query, cron: undefined } })
  }
}, { immediate: true })

function reload() {
  void refresh()
  void cluster.refresh()
}

function search() {
  const { keyword, jobId, enabled, batchId, includeBenchmarks, resourceId } = form.value
  if (jobId.trim() && !/^[1-9]\d*$/.test(jobId.trim())) {
    ElMessage.warning('任务编号必须是正整数')
    return
  }
  const query = { resourceId: resourceId || undefined, keyword: keyword.trim() || undefined, jobId: jobId.trim() || undefined,
    enabled: enabled || undefined, batchId: batchId || undefined, includeBenchmarks: includeBenchmarks ? 'true' : undefined }
  if (router.resolve({query}).fullPath === route.fullPath) reload()
  else void router.push({query})
}

function reset() {
  form.value = { keyword: '', jobId: '', resourceId: '', enabled: '', batchId: '', includeBenchmarks: false }
  search()
}

function turn(delta: number) {
  const history = cursors.value.slice()
  if (delta < 0) history.pop()
  else if (data.value?.total === null) history.push(data.value.items.at(-1)!.jobId)
  void router.push({ query: { ...route.query, page: String(page.value + delta), cursors: history.join(',') || undefined } })
}

function history(job: Job) {
  void router.push({path: '/executions', query: {jobId: job.jobId, includeBenchmarks: job.batchId || filters.value.includeBenchmarks ? 'true' : undefined}})
}

async function copy(id: string) {
  try {
    await navigator.clipboard.writeText(id)
    ElMessage.success('已复制任务编号')
  } catch {
    ElMessage.info('请手动复制编号 ' + id)
  }
}
</script>

<template>
  <div class="page">
    <section class="panel">
      <form class="toolbar filters" @submit.prevent="search">
        <el-input v-model="form.keyword" aria-label="任务名称" placeholder="任务名称" clearable />
        <el-input v-model="form.jobId" aria-label="任务编号" placeholder="任务编号" clearable />
        <el-select v-model="form.enabled" aria-label="启停状态" placeholder="全部状态" clearable @change="search">
          <el-option label="已启用" value="true" /><el-option label="已暂停" value="false" />
        </el-select>
        <el-checkbox v-model="form.includeBenchmarks" @change="form.batchId = ''; search()">包含压测数据</el-checkbox>
        <el-tag v-if="form.batchId" closable @close="form.batchId=''; search()">批次 {{ form.batchId }}</el-tag>
        <el-tag v-if="form.resourceId" closable @close="form.resourceId=''; search()">引用脚本 #{{ form.resourceId }}</el-tag>
        <el-button native-type="submit" :icon="Search">查询</el-button>
        <el-button text @click="reset">重置</el-button>
        <el-button type="primary" :icon="Plus" class="new" @click="action={mode:'create'}">新建任务</el-button>
      </form>
    </section>
    <JobDrawer v-if="action" :action="action" :offline="offline" @close="action=undefined"
               @saved="saved=$event; action=undefined; reload()" @refresh="reload" />
    <RunNow v-if="running" :job="running" :offline="offline" @close="running=undefined" @refresh="reload" />
    <el-alert v-if="offline" type="warning" :closable="false">暂无可写调度实例，可准备草稿。<router-link to="/cluster/schedulers">查看调度器节点</router-link></el-alert>
    <el-alert v-else-if="cluster.error.value" type="warning" :closable="false">调度实例可写状态暂不可用 · {{ cluster.error.value }}</el-alert>
    <el-alert v-if="saved" type="success" @close="saved=undefined">
      已保存 #{{ saved.jobId }} · {{ saved.jobName }} · {{ saved.enabled ? '已启用 · 下次触发时间' : '已暂停 · 暂停前计划时间' }}
      {{ formatTime(saved.nextFireTime) }} · 版本 {{ saved.version }}
      <el-button link type="primary" @click="history(saved)">查看执行记录</el-button>
      <el-button link type="primary" @click="router.push({path:'/jobs',query:{jobId:saved.jobId,includeBenchmarks:saved.batchId?'true':undefined}})">按编号定位</el-button>
    </el-alert>
    <section class="panel">
      <header class="panel-head">
        <strong>定时计划</strong>
        <span class="muted">上海时间 · {{ updatedAt ? '更新于 ' + formatTime(updatedAt) : '尚未更新' }}</span>
        <el-button :icon="RefreshCw" :loading="loading" @click="reload">刷新</el-button>
      </header>
      <el-alert v-if="error" type="error" :closable="false">{{ data ? '数据已过期 · ' : '' }}{{ error }} <el-button link @click="reload">重试</el-button></el-alert>
      <el-alert v-if="data?.total === null" type="warning" :closable="false">全库查询暂不可用。当前为调度实例原始列表，无法识别或排除压测计划，数据范围未知。</el-alert>
      <div v-if="!data && loading" class="empty muted">正在加载任务…</div>
      <template v-if="data">
        <div v-if="data.items.length" class="table-scroll">
          <table>
            <thead><tr><th>任务名称 / 编号</th><th>Cron / 触发规则</th><th>状态</th><th>下次触发时间</th><th>版本</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="row in data.items" :key="row.jobId">
                <td>
                  <strong>{{ row.jobName }}</strong>
                  <button class="copy" :title="row.jobId" aria-label="复制任务编号" @click="copy(row.jobId)">#{{ row.jobId }} <Copy :size="12" /></button>
                  <small v-if="row.shardId != null">分片 {{ row.shardId }}</small>
                  <small v-if="row.batchId" class="batch">压测批次 {{ row.batchId }}</small>
                </td>
                <td><code>{{ row.cronExpression }}</code><small>{{ inspectCron(row.cronExpression).description || '规则待核对' }}</small>
                  <small>{{ row.resourceId ? 'Python 脚本 #' + row.resourceId : '模拟执行' }}</small>
                </td>
                <td><span class="state" :class="{enabled:row.enabled}">{{ row.enabled ? '已启用' : '已暂停' }}</span></td>
                <td><small v-if="!row.enabled">暂停前计划时间</small>{{ formatTime(row.nextFireTime) }}</td>
                <td>{{ row.version }}</td>
                <td>
                  <el-button link type="primary" :disabled="offline" @click="action={mode:'edit',job:row}">{{ row.batchId ? '改名' : '编辑' }}</el-button>
                  <el-button link type="primary" :disabled="offline || !!row.batchId" @click="action={mode:row.enabled?'pause':'resume',job:row}">{{ row.enabled ? '暂停' : '恢复' }}</el-button>
                  <el-button v-if="!row.batchId && data.total != null" link type="primary" :disabled="offline || !!error" @click="running=row">立即执行</el-button>
                  <el-button link type="primary" @click="history(row)">查看历史</el-button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="empty muted">{{ hasFilters || page > 1 ? '无匹配记录' : '暂无任务' }}
          <el-button v-if="hasFilters" link type="primary" @click="reset">重置条件</el-button>
        </div>
        <footer class="toolbar">
          <span v-if="data.total != null" class="muted">共 {{ data.total }} 项</span>
          <el-button :disabled="loading || page <= 1" @click="turn(-1)">上一页</el-button>
          第 {{ page }} 页
          <el-button :disabled="loading || !more" @click="turn(1)">下一页</el-button>
        </footer>
      </template>
    </section>
  </div>
</template>

<style scoped>
.filters, footer { gap: 10px; flex-wrap: wrap }
.filters .el-input { width: 170px; max-width: 100% }
.filters .el-select { width: 125px }
.filters .el-button, footer .el-button { margin-left: 0 }
.filters .new, .panel-head .el-button { margin-left: auto }
.panel-head { justify-content:flex-start; gap:12px }
.muted, small { color: var(--muted); font-size: 12px }
.table-scroll { overflow-x: auto }
table { width: 100%; min-width: 920px; text-align:left; border-collapse: collapse; font-size:13px; font-variant-numeric: tabular-nums }
td, th { padding: 13px 16px; border-bottom: 1px solid var(--line); white-space: nowrap }
td:nth-child(-n+2) { white-space:normal; overflow-wrap:anywhere; max-width: 250px; min-width: 140px }
thead { background:#859abe0c; color: var(--muted) }
tbody tr:hover { background:#859abe0d }
td small { display:block; margin-top:5px }
.copy { background:none; border:0; padding:0; display:flex; align-items:center; gap:5px; margin-top:4px; color:var(--muted); cursor:pointer; font-size:12px; overflow-wrap:anywhere }
.copy:hover, code { color:var(--accent) }
.batch { color:var(--yellow) }
.state { color:var(--muted) }
.state::before { content:''; display:inline-block; width:7px; height:7px; background:currentColor; border-radius:50%; margin-right:6px }
.enabled { color:var(--green) }
.empty { padding:56px 12px; text-align:center }
footer { justify-content:flex-end; padding-top:16px }
@media (max-width: 600px) {
  .filters .el-input, .filters .el-select { width:100% }
}
</style>
