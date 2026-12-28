<script setup lang="ts">
import { computed, ref, watchEffect } from 'vue'
import { Download } from 'lucide-vue-next'
import { formatTime } from '@/utils/time'
import type { AttemptFile, AttemptOutput } from './records'

const props = defineProps<{ execution: string; output: AttemptOutput; offline: boolean }>()
const names = { STDOUT: '标准输出', STDERR: '标准错误', ARTIFACT: '运行产物' }
const states = { PENDING: '待上传', READY: '可下载', LOST: '无法恢复', EXPIRED: '已过期', DAMAGED: '校验失败' }
const now = ref(Date.now())
const artifacts = computed(() => props.output.files.filter(f => f.kind === 'ARTIFACT'))
function status(file: AttemptFile) {
  return Date.parse(file.expiresAt) <= now.value ? 'EXPIRED' : file.status
}
// 程序和传输均结束后已停止轮询，仍需在过期时收起下载入口。
watchEffect(cleanup => {
  const deadlines = props.output.files.map(f => Date.parse(f.expiresAt)).filter(t => t > now.value)
  if (!deadlines.length) return
  const timer = window.setTimeout(() => { now.value = Date.now() },
    Math.min(86400000, Math.max(1, Math.min(...deadlines) - Date.now())))
  cleanup(() => window.clearTimeout(timer))
})
</script>

<template>
  <section class="files" :aria-label="'第 ' + output.attemptNo + ' 次日志与产物'">
    <p v-if="output.collecting" role="status">正在收集日志与产物，文件待上传</p>
    <p v-else-if="output.files.some(f => status(f) === 'PENDING')" class="muted">
      等待原节点与私有存储确认文件。系统会自动补传，无需重新执行。
    </p>
    <p v-if="output.reason" role="alert">{{ output.reason }}</p>
    <div v-for="file in output.files" :key="file.fileId" class="file">
      <div class="toolbar">
        <strong>{{ file.kind === 'ARTIFACT' ? file.fileName : names[file.kind] }}</strong>
        <span v-if="file.incomplete" class="warning">不完整</span>
        <span v-if="status(file) !== 'READY'" :class="{ warning: status(file) === 'PENDING' }">
          {{ states[status(file)] }}
        </span>
        <span v-else-if="offline">调度实例不可用，暂时无法下载</span>
        <a v-else :href="`/api/executions/${execution}/attempts/${output.attemptNo}/files/${file.fileId}`"
          download :aria-label="'下载 ' + file.fileName"><Download :size="14" />下载{{ file.kind === 'ARTIFACT' ? '' : '完整日志' }}</a>
      </div>
      <small class="muted">{{ file.sizeBytes }} 字节 · {{ formatTime(file.expiresAt) }} 到期</small>
      <template v-if="file.kind !== 'ARTIFACT'">
        <small v-if="file.truncated" class="muted">预览已截断，仅显示末尾 64 KiB</small>
        <pre>{{ file.preview || '（空）' }}</pre>
      </template>
    </div>
    <p v-if="!output.collecting && !output.reason && !artifacts.length" class="muted">无运行产物</p>
  </section>
</template>

<style scoped>
.files { display:grid; gap:12px; margin-top:16px }
.file { border-top:1px solid var(--line); padding-top:12px; min-width:0 }
.toolbar { gap:10px; flex-wrap:wrap }
small { display:block; font-size:12px; margin-top:4px }
a { display:inline-flex; gap:4px; align-items:center; color:var(--accent); margin-left:auto }
.warning { color:var(--yellow) }
[role=alert] { color:var(--red) }
pre { white-space:pre-wrap; max-height:180px; overflow:auto; margin:8px 0 0; padding:10px;
  background:color-mix(in srgb,var(--muted) 9%,var(--panel)); border-radius:6px }
</style>
