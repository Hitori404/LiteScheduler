<script setup lang="ts">
import { computed, ref, reactive, nextTick } from 'vue'
import { ElMessageBox } from 'element-plus'
import { useQuery } from '@/composables/useQuery'
import { get } from '@/api/http'
import { inspectCron } from '@/utils/cron'
import { Play, FlaskConical, Activity, ArrowRight } from 'lucide-vue-next'
import { errorText, write, ApiError } from '@/api/http'
import { formatTime } from '@/utils/time'
import { type Mode, type Run, phases, finished, workload, metric } from './model'
import Rounds from './Rounds.vue'
import ClusterSamples from './ClusterSamples.vue'
import { useRun } from './useRun'

const { mode } = defineProps<{ mode: Mode }>()
const { run, runId, path, snapshot, connection, track } = useRun(mode)
const { loading, error, refresh, data } = snapshot
const cluster = mode === 'cluster'
const health = cluster ? useQuery(signal => get<{writable: boolean, nodes: { alive: boolean }[]}>('/api/cluster', {}, signal), 5000) : null
const unavailable = computed(() => cluster && (!!health?.error.value || !health?.data.value?.writable))
const cron = ref('*/10 * * * * *')
const expression = computed(() => inspectCron(cron.value))
const reportId = computed(() => finished(run.value) ? run.value?.reportId : undefined)
const report = useQuery(signal => reportId.value ? get<Run>('/api/reports/' + encodeURIComponent(reportId.value), {}, signal) : Promise.resolve(undefined), 0, () => reportId.value)
const draft = reactive({ count: '40', seconds: '4', rounds: '5', timeout: '60', intervals: '1000, 100' })
const fields = [
  ['count', '每轮任务数', 10000], ['seconds', '到期窗口（秒）', 3600], ['rounds', '正式轮数', 100],
  ['timeout', '观察超时（秒）', 7200], ['intervals', '分发间隔（毫秒）', 60000]
] as const
const intervals = computed(() => draft.intervals.split(/[,，]/).map(s => s.trim()))
const attempted = ref(false)
const form = ref<HTMLFormElement>()
const issues = computed(() => {
  const errors: Record<string, string> = {}
  if (cluster) {
    if (!/^\d+$/.test(draft.count) || +draft.count < 1 || +draft.count > 500) errors.count = '请输入 1 至 500 的整数'
    if (expression.value.error) errors.cron = expression.value.error
    return errors
  }
  for (const [key, , max] of fields) {
    const values = key === 'intervals' ? intervals.value : [draft[key].trim()]
    if (values.some(s => !/^\d+$/.test(s) || Number(s) < 1 || Number(s) > max)) errors[key] = '请输入 1 至 ' + max + ' 的整数'
    else if (values.length > 10 || new Set(values.map(Number)).size !== values.length) errors[key] = '最多 10 档，间隔不能重复'
  }
  if (!errors.timeout && Number(draft.timeout) < Number(draft.seconds) + 2) errors.timeout = '观察超时至少比窗口多 2 秒'
  return errors
})
const busy = ref(false)
const notice = ref('')
async function start() {
  attempted.value = true
  if (Object.keys(issues.value).length) {
    await nextTick()
    form.value?.querySelector<HTMLInputElement>('[aria-invalid=true]')?.focus()
    return
  }
  if (unavailable.value || busy.value || runId.value || !data.value || error.value) return
  busy.value = true
  notice.value = ''
  try {
    if (cluster && !await confirmAction('启动当前集群压测', '确认启动',
      '本批 ' + draft.count + ' 个计划，' + expression.value.description + '（' + cron.value + '）。与普通任务共享资源，可能增加积压。结束批次时仅暂停本批计划，已产生的执行继续处理。')) return
    if (unavailable.value || runId.value) return
    const r = await write<Run>('POST', '/api/benchmarks', cluster ? { mode, count: Number(draft.count), cronExpression: cron.value.trim() } : {
      mode, count: Number(draft.count), rounds: Number(draft.rounds),
      intervals: intervals.value.map(Number), seconds: Number(draft.seconds), timeout: Number(draft.timeout)
    })
    track(r.runId)
  } catch (e) {
    notice.value = errorText(e)
    if (e instanceof ApiError && (e.uncertain || e.status === 409)) await refresh()
  } finally { busy.value = false }
}

async function confirmAction(title: string, confirmButtonText: string, message: string) {
  return ElMessageBox.confirm(message, title, { confirmButtonText, cancelButtonText: '取消', type: 'warning' }).then(() => true, () => false)
}

async function stop() {
  const current = run.value
  if (!current?.canStop || busy.value || unavailable.value) return
  busy.value = true
  notice.value = ''
  try {
    if (!await confirmAction(cluster ? '结束批次' : '停止实验', cluster ? '确认结束' : '确认停止',
      current.runId + (cluster ? ' · 仅暂停本批计划，已排队、运行和等待重试的执行继续处理。' : ' · 只回收本次隔离项目。保留已完成轮次，结果不完整。'))) return
    if (run.value?.runId !== current.runId || !run.value.canStop || unavailable.value) return
    await write('POST', path.value + '/stop')
    await refresh()
  } catch (e) {
    notice.value = errorText(e)
    await refresh()
  } finally { busy.value = false }
}
</script>

<template>
  <div class="page">
    <div class="panel-head banner">
      <h1 v-if="cluster" class="toolbar"><Activity :size="21" />当前集群 <small class="warning">与普通任务共享资源</small></h1>
      <h1 v-else class="toolbar"><FlaskConical :size="21" />隔离环境</h1>
      <RouterLink class="toolbar" to="/benchmarks/reports">压测报告 <ArrowRight :size="16" /></RouterLink>
    </div>
    <el-alert v-if="notice" :title="notice" type="error" @close="notice = ''" />
    <div v-if="error" role="alert" class="toolbar warning">{{ run ? '进度可能过期 · ' : '' }}{{ error }}
      <el-button @click="refresh()">重试</el-button>
      <RouterLink v-if="runId" :to="{ query: {} }">查找当前运行</RouterLink>
    </div>
    <p v-if="unavailable" class="warning">{{ health?.error.value || (health?.loading.value ? '正在核对集群' : '没有可写实例') }}</p>
    <div v-if="!runId" class="setup">
      <form ref="form" class="panel" @submit.prevent="start">
        <div v-if="cluster">
          <h2>批次配置</h2>
          <div class="fields">
            <label>任务数<el-input v-model="draft.count" aria-label="任务数" :disabled="busy" :aria-invalid="attempted && !!issues.count" />
              <small v-if="attempted" class="failure">{{ issues.count }}</small></label>
            <label>六段 Cron<el-input v-model="cron" aria-label="六段 Cron" :disabled="busy" :aria-invalid="!!issues.cron" />
              <small :class="issues.cron ? 'failure' : 'muted'">{{ issues.cron || expression.description }}</small></label>
          </div>
        </div>
        <template v-else>
        <div class="panel-head"><h2>负载配置</h2><span class="muted">各档间隔分别预热</span></div>
        <div class="fields">
          <label v-for="[key, label] in fields" :key="key">{{ label }}
            <el-input v-model="draft[key]" :aria-label="label" :aria-invalid="attempted && !!issues[key]" :disabled="busy" />
            <small v-if="attempted && issues[key]" class="failure">{{ issues[key] }}</small>
            <small v-else-if="key === 'intervals'" class="muted">多档间隔用逗号分隔</small>
          </label>
        </div>
        </template>
        <el-button type="primary" native-type="submit" :loading="busy" :disabled="unavailable || !data || !!error || loading"><Play :size="15" />{{ cluster ? '启动批次' : '启动实验' }}</el-button>
      </form>
      <section v-if="cluster" class="panel">
        <h2>本批次影响</h2>
        <p>存活节点 {{ health?.data.value?.nodes.filter(n => n.alive).length ?? '未知' }} · 计划将持续触发，直到手动结束批次。</p>
        <p class="muted">负载可能增加普通任务的调度延迟。可在运行中查看节点和分片，观察扩容前后的积压变化。</p>
        <RouterLink to="/cluster/schedulers">管理调度器节点 →</RouterLink>
      </section>
      <section v-else class="panel">
        <h2>实验对照</h2>
        <p class="muted">在独立集群内比较相同负载。测试计划、执行和消息均与当前集群隔离。</p>
        <div class="matrix">
          <span>每档间隔</span><strong>单实例</strong><strong>双实例</strong>
          <template v-for="shape in ['均匀到期', '同秒突发']" :key="shape">
            <span>{{ shape }}</span>
            <b v-for="n in [1, 2]" :key="n">{{ issues.rounds ? '—' : draft.rounds + ' 轮' }}</b>
          </template>
        </div>
        <small class="muted">仅正式轮次计入报告。可以离开本页，实验会在后台继续。</small>
      </section>
    </div>
    <section v-else class="panel">
      <div class="panel-head">
        <h2 class="toolbar"><Activity :size="18" />{{ run ? phases[run.phase] ?? '未知状态 ' + run.phase : '读取运行快照' }}</h2>
        <span :class="connection === '正在重连' ? 'warning' : 'muted'">{{ connection }} {{ formatTime(run?.sampledAt) }}</span>
      </div>
      <code>运行编号 {{ runId }}</code>
      <template v-if="run">
        <div v-if="cluster" class="toolbar">
          <code>批次 {{ run.batchId || '待登记' }} · {{ run.parameters?.cronExpression }}</code>
          <RouterLink :to="{ path: '/cluster/schedulers', query: { runId } }">节点扩容</RouterLink>
          <RouterLink :to="{ path: '/cluster/shards', query: { runId } }">查看分片</RouterLink>
        </div>
        <p v-else>{{ workload(run) }}</p>
        <div class="stats">
          <div v-for="(value, label) in cluster ? { 已登记: run.registered, 已到期: run.due, 成功: run.completed, 最终失败: run.failed, 已取消: run.cancelled, 未结束: run.remaining, 每秒完成: run.completedPerSecond, 到期积压: run.backlog } : { 已到期: run.due, 已调度: run.scheduled, 已确认发布: run.sent, 成功: run.completed, 到期积压: run.backlog }" :key="label">
            <span class="muted">{{ label }}</span><strong>{{ metric(value) }}</strong>
          </div>
        </div>
        <p v-if="run.error" class="failure">{{ run.error }}</p>
        <div v-if="finished(run)" class="toolbar">
          <template v-if="reportId">
            <b v-if="report.data.value" :class="report.data.value.ok ? 'pass' : 'failure'">{{ report.data.value.ok ? '对账通过' : '对账失败' }}</b>
            <span class="failure">{{ report.error.value }}</span>
            <RouterLink :to="{ path: '/benchmarks/reports', query: { reportId } }">打开报告</RouterLink>
          </template>
          <span v-else class="warning">报告未保存，无法清理明细</span>
          <RouterLink :to="{ query: {} }">新建实验</RouterLink>
        </div>
        <p v-else-if="run.phase === 'STOPPING'" class="warning">{{ cluster ? '等待确认暂停本批计划' : '等待回收隔离环境' }}</p>
        <el-button v-else-if="run.canStop && phases[run.phase]" :disabled="unavailable || !!error" type="danger" plain :loading="busy" @click="stop">
          {{ cluster ? '结束批次' : '停止实验' }}
        </el-button>
      </template>
    </section>
    <ClusterSamples v-if="cluster" :samples="run?.clusterSamples" />
    <Rounds :rounds="report.data.value?.rounds ?? run?.rounds" />
  </div>
</template>

<style scoped>
.banner { margin: 0; }
.banner svg { color: var(--accent); }
.setup { display: grid; gap: 16px; grid-template-columns: 1.2fr 1fr; }
.fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); margin-bottom: 20px; gap: 16px; }
.fields label:last-child { grid-column: 1 / -1; }
.fields .el-input { margin-top: 6px; }
.pass { color: var(--green); }
.failure { color: var(--red); }
.warning { color: var(--yellow); }
p { margin: 10px 0; }
.matrix { display: grid; grid-template-columns: repeat(3, 1fr); text-align: center; align-items: center; gap: 6px; margin: 20px 0; }
.matrix b { color: var(--accent); background: #213149; border-radius: 4px; font-size: 17px; padding: 12px 4px; }
.stats { display: grid; grid-template-columns: repeat(auto-fit,minmax(110px,1fr)); margin: 18px 0; gap: 10px; }
.stats div { border-top: 2px solid var(--accent); padding: 12px; background: #12161e; }
.stats strong { display: block; font-size: 22px; }
.stats div:last-child { border-color: var(--yellow); }
@media (max-width: 820px) { .setup { grid-template-columns: 1fr; } }
</style>
