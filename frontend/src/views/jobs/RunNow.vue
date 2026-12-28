<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { ApiError, errorText, write } from '@/api/http'
import { usePendingRequest } from '@/composables/usePendingRequest'
import { endpoint, type Job } from './jobs'

const props = defineProps<{ job: Job, offline?: boolean }>()
const emit = defineEmits<{ close: [], refresh: [] }>()
const router = useRouter()
const { pending, remember } = usePendingRequest('litescheduler.pendingRun.' + props.job.jobId)
const busy = ref(false)
const error = ref('')

async function run() {
  if (busy.value || props.offline) return
  busy.value = true
  error.value = ''
  try {
    const request = pending.value || JSON.stringify({ requestId: crypto.randomUUID(), version: props.job.version })
    remember(request)
    const { executionId } = await write<{ executionId: string }>('POST', endpoint + '/' + props.job.jobId + '/run-now', JSON.parse(request))
    remember('')
    emit('close')
    await router.push({ path: '/executions', query: { executionId } })
  } catch (err) {
    if (err instanceof ApiError && !err.uncertain && err.status < 500) {
      remember('')
      emit('refresh')
    }
    error.value = errorText(err)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" title="立即执行" width="min(460px, 94vw)" append-to-body
             :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" @close="emit('close')">
    <strong>{{ job.jobName }} · #{{ job.jobId }}</strong>
    <p v-if="job.resourceId">Python 脚本 #{{ job.resourceId }} · 参数 {{ JSON.stringify(job.arguments) }} · 最多 {{ job.maxAttempts }} 次</p>
    <p v-else>模拟执行</p>
    <p>本次执行独立排队，保留计划的{{ job.enabled ? '下次触发时间' : '暂停状态' }}。</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <el-alert v-if="pending && !busy" type="warning" :closable="false">
      上次请求结果待核对。用原请求重试会返回已受理的执行，若未受理则提交一次。
    </el-alert>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">返回</el-button>
      <el-button type="primary" :loading="busy" :disabled="offline" @click="run">{{ pending ? '用原请求重试' : '确认执行' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
p, strong { line-height: 1.7; overflow-wrap: anywhere; white-space: pre-wrap }
[role=alert] { color: var(--red) }
</style>
