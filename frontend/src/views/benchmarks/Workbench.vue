<script setup lang="ts">
import { computed, ref, reactive, nextTick } from 'vue'
import { Play, FlaskConical, Activity, ArrowRight } from 'lucide-vue-next'
import { errorText, write, ApiError } from '@/api/http'
import { formatTime } from '@/utils/time'
import { type Mode, type Run, phases, finished, workload, metric } from './model'
import { useRun } from './useRun'

const { mode } = defineProps<{ mode: Mode }>()
const { run, runId, snapshot, connection, track } = useRun(mode)
const { loading, error, refresh, data } = snapshot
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
  if (busy.value || runId.value || !data.value || error.value) return
  busy.value = true
  notice.value = ''
  try {
    const r = await write<Run>('POST', '/api/benchmarks', {
      mode, count: Number(draft.count), rounds: Number(draft.rounds),
      intervals: intervals.value.map(Number), seconds: Number(draft.seconds), timeout: Number(draft.timeout)
    })
    track(r.runId)
  } catch (e) {
    notice.value = errorText(e)
    if (e instanceof ApiError && (e.uncertain || e.status === 409)) await refresh()
  } finally { busy.value = false }
}
</script>

<template>
  <div class="page">
    <div class="panel-head banner">
      <h1 class="toolbar"><FlaskConical :size="21" />隔离环境</h1>
      <RouterLink class="toolbar" to="/benchmarks/reports">压测报告 <ArrowRight :size="16" /></RouterLink>
    </div>
    <el-alert v-if="notice" :title="notice" type="error" @close="notice = ''" />
    <div v-if="error" role="alert" class="toolbar warning">{{ run ? '进度可能过期 · ' : '' }}{{ error }}
      <el-button @click="refresh()">重试</el-button>
      <RouterLink v-if="runId" :to="{ query: {} }">查找当前运行</RouterLink>
    </div>
    <div v-if="!runId" class="setup">
      <form ref="form" class="panel" @submit.prevent="start">
        <div class="panel-head"><h2>负载配置</h2><span class="muted">各组合单独预热</span></div>
        <div class="fields">
          <label v-for="[key, label] in fields" :key="key">{{ label }}
            <el-input v-model="draft[key]" :aria-label="label" :aria-invalid="attempted && !!issues[key]" :disabled="busy" />
            <small v-if="attempted && issues[key]" class="failure">{{ issues[key] }}</small>
            <small v-else-if="key === 'intervals'" class="muted">多档间隔用逗号分隔</small>
          </label>
        </div>
        <el-button type="primary" native-type="submit" :loading="busy" :disabled="!data || !!error || loading"><Play :size="15" />启动实验</el-button>
      </form>
      <section class="panel">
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
        <p>{{ workload(run) }}</p>
        <div class="stats">
          <div v-for="(value, label) in { 已到期: run.due, 已调度: run.scheduled, 已确认发布: run.sent, 成功: run.completed, 到期积压: run.backlog }" :key="label">
            <span class="muted">{{ label }}</span><strong>{{ metric(value) }}</strong>
          </div>
        </div>
        <p v-if="run.error" class="failure">{{ run.error }}</p>
        <RouterLink v-if="finished(run)" :to="{ query: {} }">新建实验</RouterLink>
      </template>
    </section>
  </div>
</template>

<style scoped>
.banner { margin: 0; }
.banner svg { color: var(--accent); }
.setup { display: grid; gap: 16px; grid-template-columns: 1.2fr 1fr; }
.fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); margin-bottom: 20px; gap: 16px; }
.fields label:last-child { grid-column: 1 / -1; }
.fields .el-input { margin-top: 6px; }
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
