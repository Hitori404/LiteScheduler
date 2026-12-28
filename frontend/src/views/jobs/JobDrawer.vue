<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { ApiError, errorText, get, write } from '@/api/http'
import { formatTime } from '@/utils/time'
import { inspectCron } from '@/utils/cron'
import { type Action, type Job, endpoint, programDraft, programBody } from './jobs'
import ProgramFields from './ProgramFields.vue'
import CronField from './CronField.vue'
import Cron from './Cron.vue'

const props = defineProps<{ action: Action, offline?: boolean }>()
const emit = defineEmits<{ close: [], saved: [Job], refresh: [] }>()
const { action } = props
const title = {create:'新建任务',edit:'编辑任务',pause:'暂停计划',resume:'恢复计划'}[action.mode]
const name = ref('')
const cron = ref(action.mode === 'create' ? action.cron ?? '' : '')
const configuring = ref(false)
const busy = ref(false)
const nameError = ref('')
const cronError = ref('')
const issue = ref('')
const uncertain = ref(false)
const plan = ref<Job | undefined>(action.mode === 'create' ? undefined : action.job)
const program = ref(programDraft(plan.value))
const latest = ref<Job>()
const blocked = ref(action.mode === 'edit')
const conflict = ref(false)
const missing = ref(false)
const path = plan.value ? endpoint + '/' + plan.value.jobId : endpoint
const editing = action.mode === 'edit' || action.mode === 'create'
const batch = action.mode === 'create' ? undefined : action.job.batchId
const locked = computed(() => busy.value || uncertain.value || missing.value || (blocked.value && !conflict.value))

async function readLatest() {
  busy.value = true
  try {
    const current = await get<Job>(path)
    if (conflict.value) latest.value = current
    else {
      plan.value = current
      program.value = programDraft(current)
      name.value = current.jobName
      cron.value = current.cronExpression
      issue.value = ''
      blocked.value = false
    }
  } catch (error) {
    issue.value = errorText(error)
    missing.value = error instanceof ApiError && error.status === 404
    if (missing.value) emit('refresh')
  } finally {
    busy.value = false
  }
}
if (action.mode === 'edit') void readLatest()

function accept() {
  plan.value = latest.value
  latest.value = undefined
  blocked.value = conflict.value = false
  issue.value = ''
}
const nameIssue = computed(() => !name.value.trim() ? '请输入任务名称' : [...name.value].length > 128 ? '任务名称最多 128 个字符' : '')

async function discard() {
  if (busy.value) return false
  const changed = editing && (name.value !== (plan.value?.jobName ?? '') || cron.value !== (plan.value?.cronExpression ?? '')
    || JSON.stringify(program.value) !== JSON.stringify(programDraft(plan.value)))
  if (!uncertain.value && (!changed || (blocked.value && !conflict.value))) return true
  return ElMessageBox.confirm('未保存的修改将丢失。', '放弃更改？', {
    confirmButtonText:'放弃更改', cancelButtonText:'继续填写', type:'warning'
  }).then(() => true, () => false)
}
onBeforeRouteLeave(discard)
async function close() {
  if (await discard()) emit('close')
}

async function save() {
  if (locked.value || props.offline || blocked.value) return
  nameError.value = editing ? nameIssue.value : ''
  cronError.value = editing && !batch ? inspectCron(cron.value).error ?? '' : ''
  issue.value = ''
  if (nameError.value || cronError.value) {
    focusInvalid()
    return
  }
  if (editing && program.value.python) {
    if (!program.value.resourceId) issue.value = '请选择可用脚本'
    else if (!Number.isInteger(program.value.timeoutSeconds) || program.value.timeoutSeconds < 1) {
      issue.value = '最长运行时间必须为正整数'
    }
    if (issue.value) return
  }
  busy.value = true
  try {
    const body = {jobName: name.value.trim(), cronExpression: cron.value.trim(), ...programBody(program.value, plan.value)}
    const version = plan.value?.version
    const result = action.mode === 'create'
      ? await write<Job>('POST', path, body)
      : action.mode === 'edit'
        ? await write<Job>('PUT', path, { ...body, version })
        : await write<Job>('POST', path + '/' + action.mode, { version })
    emit('saved', { ...result, batchId: batch ?? result.batchId })
  } catch (error) {
    const message = errorText(error)
    if (error instanceof ApiError && error.status === 400 && /cron|触发/i.test(message)) cronError.value = message
    else if (error instanceof ApiError && error.status === 400 && /jobName|名称/i.test(message)) nameError.value = message
    else issue.value = message
    uncertain.value = error instanceof ApiError && error.uncertain
    if (error instanceof ApiError && error.status === 409 && plan.value) {
      conflict.value = blocked.value = true
      await readLatest()
      emit('refresh')
    } else if (error instanceof ApiError && error.status === 404 && plan.value) {
      missing.value = true
      emit('refresh')
    } else if (uncertain.value) emit('refresh')
    focusInvalid()
  } finally {
    busy.value = false
  }
}
function focusInvalid() {
  void nextTick(() => {
    if (nameError.value || cronError.value) {
      document.querySelector<HTMLInputElement>(nameError.value ? '#job-name' : 'input[aria-label="Cron 表达式"]')?.focus()
    }
  })
}
</script>

<template>
  <el-drawer :model-value="true" :title="configuring ? '配置 Cron 表达式' : title" size="min(520px, 100vw)"
             :before-close="close" :close-on-click-modal="false" :show-close="!busy">
    <Cron v-if="configuring" :initial="cron" @cancel="configuring=false" @apply="cron=$event; cronError=''; configuring=false" />
    <div v-else class="draft">
      <el-alert v-if="issue" type="error" :closable="false">{{ issue }}</el-alert>
      <el-alert v-if="offline" type="warning" :closable="false">尚未确认有可写调度实例，已保留草稿。<el-button link @click="emit('refresh')">刷新</el-button></el-alert>
      <div v-if="plan" class="details">
        <div>#{{ plan.jobId }} <span>版本 {{ plan.version }} · {{ plan.enabled ? '已启用' : '已暂停' }}</span></div>
        <div>{{ plan.enabled ? '下次触发时间' : '暂停前计划时间' }} <span>{{ formatTime(plan.nextFireTime) }}</span></div>
        <small v-if="batch">压测批次 {{ batch }} 仅可修改名称。</small>
        <small v-else-if="editing">改名或调整执行配置会保留计划时间。修改 Cron 后由服务端重算，启停状态保持不变。</small>
        <template v-else>
          <strong>{{ plan.jobName }}</strong> · <code>{{ plan.cronExpression }}</code>
          <p>{{ plan.enabled ? '仅停止后续触发，已生成的执行仍可继续' : '从恢复后的第一个触发点重新开始，暂停期间不补跑。' }}</p>
        </template>
      </div>
      <div v-if="latest && plan" class="details">
        <div>最新值 <strong>版本 {{ latest.version }}</strong></div>
        <div :class="{diff:latest.jobName!==name}">名称 <span>{{ latest.jobName }}</span></div>
        <div :class="{diff:latest.cronExpression!==cron}">Cron <code>{{ latest.cronExpression }}</code></div>
        <div :class="{diff:latest.enabled!==plan.enabled}">状态 <span>{{ latest.enabled ? '已启用' : '已暂停' }}</span></div>
        <div :class="{diff:latest.nextFireTime!==plan.nextFireTime}">计划时间 <span>{{ formatTime(latest.nextFireTime) }}</span></div>
        <div :class="{diff:JSON.stringify(programDraft(latest))!==JSON.stringify(program)}">执行配置
          <span v-if="latest.resourceId">#{{ latest.resourceId }} · {{ JSON.stringify(latest.arguments) }} · {{ latest.timeoutSeconds }} 秒 · 最多 {{ latest.maxAttempts }} 次</span>
          <span v-else>模拟执行</span>
        </div>
        <small>高亮项与当前草稿或原计划不同。</small>
        <el-button v-if="editing || latest.enabled===plan.enabled" @click="accept">已核对，使用最新版本</el-button>
        <p v-else>状态已变化，请返回列表核对。</p>
      </div>
      <el-button v-if="blocked && !latest && !busy && !missing" @click="readLatest">重新读取最新计划</el-button>
      <template v-if="editing">
      <div>
        <label for="job-name">任务名称 <small>{{ [...name].length }} / 128</small></label>
        <el-input id="job-name" v-model="name" aria-label="新任务名称" :disabled="locked" placeholder="请输入任务名称" @input="nameError=''" />
        <p v-if="nameError" role="alert">{{ nameError }}</p>
      </div>
      <div>
        <div class="label">Cron 表达式 <el-button type="primary" link :disabled="locked || !!batch" @click="configuring=true">配置 Cron</el-button></div>
        <CronField v-model="cron" :disabled="locked || !!batch" :error="cronError" @update:model-value="cronError=''" />
      </div>
      <div class="details">
        <div>调度时区 <span>Asia/Shanghai</span></div>
        <div>执行方式
          <el-button-group v-if="!batch">
            <el-button :disabled="locked" :type="program.python ? 'default' : 'primary'" @click="program.python=false">模拟执行</el-button>
            <el-button :disabled="locked" :type="program.python ? 'primary' : 'default'" @click="program.python=true">Python 脚本</el-button>
          </el-button-group>
          <span v-else>模拟执行</span>
        </div>
        <small v-if="!program.python">执行器只打印任务快照。{{ plan?.resourceId ? '保存后将解除脚本绑定。' : '计划触发、消息分发、领取和结果写回均按实际流程执行。' }}</small>
        <small v-else>仅使用已审核的单个 .py 文件，支持 Python 3.14 标准库。</small>
      </div>
      <ProgramFields v-if="program.python && !batch" v-model="program" :disabled="locked" />
      </template>
      <p v-if="uncertain">请先返回列表刷新并核对结果。同名任务不能证明创建成功。</p>
    </div>
    <template v-if="!configuring" #footer>
      <el-button :disabled="busy" @click="close">取消</el-button>
      <el-button type="primary" :loading="busy" :disabled="offline || locked || blocked" @click="save">{{ editing ? '保存' : action.mode === 'pause' ? '确认暂停' : '确认恢复' }}</el-button>
    </template>
  </el-drawer>
</template>

<style scoped>
.draft { display:grid; gap:24px; font-size:14px; color:var(--text) }
label,.label,.details div { display:flex; align-items:center; justify-content:space-between; margin-bottom:10px }
.details { background:#859abe0d; border:1px solid var(--line); border-radius:6px; padding:16px }
.details { overflow-wrap:anywhere }
.diff { color:var(--yellow) }
small { font-size:12px; color:var(--muted); line-height:1.8 }
p { font-size:13px; color:var(--red); margin:8px 0 0 }
</style>
