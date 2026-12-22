<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { errorText, get, write } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import type { Report } from './model'

const props = defineProps<{ report: Report, stale: boolean }>()
const emit = defineEmits<{ refresh: [] }>()
const { data: cluster, error } = useQuery(signal => get<{ writable: boolean }>('/api/cluster', {}, signal))
const confirmedScope = ref('')
const pending = ref(false)
const failure = ref('')
const scope = computed(() => {
  const c = props.report.counts
  if (!c || ![c.jobs, c.executions, c.attempts, c.messages].every(n => Number.isSafeInteger(n) && n >= 0)) return ''
  return '批次 ' + props.report.batchId + ' · 计划 ' + c.jobs + '、执行 ' + c.executions + '、尝试 ' + c.attempts + '、消息 ' + c.messages
})
const blocker = computed(() => {
  const r = props.report
  if (props.stale) return '请等待报告刷新后再操作'
  if (r.cleanupAllowed !== true) return r.cleanupReason || '尚未确认批次可安全清理'
  if (!scope.value || !r.batchId || r.reportId !== r.runId || r.batchId !== r.runId) return '无法核实批次归属或清理范围'
  if (r.phase !== 'COMPLETED' || !r.stopped || r.remaining !== 0) return '未确认本批计划已暂停且执行已完结'
  if (error.value || !cluster.value?.writable) return '未确认有可写实例'
  return ''
})
watch([scope, blocker], () => { confirmedScope.value = '' })
async function clean() {
  if (pending.value || blocker.value || confirmedScope.value !== scope.value || !props.report.batchId) return
  pending.value = true
  confirmedScope.value = ''
  failure.value = ''
  try {
    await write('DELETE', '/api/batches/' + encodeURIComponent(props.report.batchId) + '/details')
  } catch (e) {
    failure.value = errorText(e)
  } finally {
    pending.value = false
    emit('refresh')
  }
}
</script>

<template>
  <section class="panel">
    <div class="panel-head">
      <h3>压测明细</h3>
      <span v-if="report.cleaned" class="muted">明细已清理</span>
      <el-button v-else type="danger" plain :disabled="!!blocker" :loading="pending" @click="confirmedScope = scope">清理测试数据</el-button>
    </div>
    <template v-if="!report.cleaned">
      <code>{{ scope }}</code>
      <p v-if="blocker" style="color:var(--yellow)">{{ blocker }}</p>
      <p v-if="failure" role="alert" style="color:var(--red)">{{ failure }}</p>
    </template>
    <el-dialog :model-value="!!confirmedScope" title="确认清理明细" append-to-body width="500px" @close="confirmedScope = ''">
      <code>{{ confirmedScope }}</code>
      <p>只删除本批次登记的明细。普通任务、其他批次及本批报告均保留。清理后无法追查本批执行。</p>
      <template #footer>
        <el-button @click="confirmedScope = ''">取消</el-button>
        <el-button type="danger" :disabled="!!blocker || pending" @click="clean">确认清理</el-button>
      </template>
    </el-dialog>
  </section>
</template>
