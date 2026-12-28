<script setup lang="ts">
import { ref } from 'vue'
import { errorText, write } from '@/api/http'
import { formatTime } from '@/utils/time'
import type { Execution } from './records'

const props = defineProps<{ disabled: boolean }>()
const emit = defineEmits<{ result: [notice: string, error: boolean] }>()
const target = ref<{ row: Execution; action: string }>()
const busy = ref(false)

function confirm(row: Execution, action: string) {
  if (!target.value) target.value = { row, action }
}
defineExpose({ confirm })

async function submit() {
  if (props.disabled || busy.value || !target.value) return
  busy.value = true
  const { row, action } = target.value
  const caption = '执行 #' + row.executionId + ' · 第 ' + row.currentAttempt + ' 次 · '
  try {
    if (action === '立即重试') {
      await write('POST', '/api/executions/' + row.executionId + '/retry-now', { expectedAttempt: row.currentAttempt })
      emit('result', caption + '已请求提前重试，等待调度', false)
    } else {
      await write('POST', '/api/scheduler/executions/' + row.executionId + '/cancel')
      emit('result', caption + '已取消本次执行，原计划不变', false)
    }
  } catch (err) {
    emit('result', caption + action + ' · ' + errorText(err), true)
  } finally {
    target.value = undefined
    busy.value = false
  }
}
</script>

<template>
  <el-dialog v-if="target" append-to-body :model-value="true" :title="target.action" width="min(440px, 94vw)"
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" @close="target = undefined">
    <b>执行 #{{ target.row.executionId }} · 第 {{ target.row.currentAttempt }} 次</b>
    <p>{{ target.row.jobName }} · {{ formatTime(target.row.triggeredAt ?? target.row.scheduledTime) }}</p>
    <p v-if="target.action === '立即重试'">仅提前下次重试时间，由恢复控制器安排下一次尝试。执行编号和剩余尝试次数不变。含首次最多尝试 {{ target.row.maxAttempts ?? 3 }} 次。</p>
    <p v-else>终止本次执行的后续尝试。原计划不变，已有尝试、消息与业务结果均会保留。</p>
    <p v-if="disabled">当前不可提交，请先刷新执行与调度实例状态。</p>
    <template #footer>
      <el-button :disabled="busy" @click="target = undefined">返回</el-button>
      <el-button :disabled="disabled" :loading="busy" :type="target.action === '立即重试' ? 'primary' : 'danger'" @click="submit">
        {{ target.action === '立即重试' ? '确认提前重试' : '确认取消' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
p { margin-top:10px; line-height:1.7; overflow-wrap:anywhere }
</style>
