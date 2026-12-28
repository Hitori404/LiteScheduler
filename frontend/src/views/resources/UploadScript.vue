<script setup lang="ts">
import { onMounted, ref, shallowRef } from 'vue'
import { Upload } from 'lucide-vue-next'
import { ApiError, errorText, get, upload } from '@/api/http'
import { fileSize, type ProgramResource, type ResourcePage } from './resources'

const emit = defineEmits<{ registered: [resource: ProgramResource] }>()
const endpoint = '/api/resources'
const pendingKey = 'litescheduler.pendingProgramRequest'
const requestId = ref('')
const open = ref(false)
const busy = ref(false)
const script = shallowRef<File>()
const message = ref('')

function remember(id: string) {
  requestId.value = id
  try {
    if (id) sessionStorage.setItem(pendingKey, id)
    else sessionStorage.removeItem(pendingKey)
  } catch {
    // 禁用会话存储时，当前页面仍可使用原编号重发。
  }
}

function select(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  message.value = ''
  script.value = undefined
  if (!file) return
  if (!file.name.endsWith('.py') || file.name.length <= 3) message.value = '请选择单个 .py 脚本'
  else if (!file.size) message.value = '脚本不能为空'
  else script.value = file
}

function registered(resource: ProgramResource) {
  if (resource.status === 'FAILED') {
    message.value = '资源 #' + resource.resourceId + ' 准备失败。' + (resource.failureReason || '请核对原文件。')
    emit('registered', resource)
    return
  }
  if (resource.status === 'PREPARING') {
    message.value = '资源 #' + resource.resourceId + ' 正在准备，请稍后核对登记。'
    return
  }
  if (resource.status !== 'READY' || !resource.resourceId) {
    message.value = '未收到有效的准备结果，请核对登记。'
    return
  }
  remember('')
  open.value = false
  script.value = undefined
  message.value = ''
  emit('registered', resource)
}

async function lookup(reason = '') {
  busy.value = true
  try {
    const { items } = await get<ResourcePage>(endpoint, { requestId: requestId.value })
    if (items.length) registered(items[0])
    else message.value = reason + '暂未查到登记，可用原脚本重发这次请求。'
  } catch (error) {
    message.value = '未能核对登记。' + errorText(error)
  } finally {
    busy.value = false
  }
}

onMounted(() => {
  try {
    requestId.value = sessionStorage.getItem(pendingKey) || ''
  } catch {
    return
  }
  if (requestId.value) void lookup()
})

async function submit() {
  if (busy.value || !script.value) return
  if (!requestId.value) remember(crypto.randomUUID())
  busy.value = true
  message.value = ''
  try {
    registered(await upload<ProgramResource>(endpoint, script.value, requestId.value))
  } catch (error) {
    if (error instanceof ApiError && !error.uncertain && error.status < 500) {
      message.value = errorText(error)
      if (error.status !== 409) remember('')
    } else {
      await lookup(error instanceof ApiError && error.status === 503 ? error.message + '。' : '')
    }
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-button type="primary" :icon="Upload" :disabled="busy" @click="open = true">
    {{ requestId ? '核对上次上传' : '上传脚本' }}
  </el-button>
  <el-dialog v-model="open" title="上传 Python 脚本" width="480px" append-to-body destroy-on-close
             :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy"
             @closed="script = undefined; if (!requestId) message = ''">
    <p>仅支持无需第三方依赖的单个 .py 文件。上传时不会运行脚本。</p>
    <label class="picker">
      <input type="file" accept=".py" aria-label="选择 Python 脚本" :disabled="busy" @change="select" />
      <span>{{ script ? '更换文件' : '选择文件' }}</span>
      <p v-if="script">{{ script.name }} · {{ fileSize(script.size) }}</p>
      <p v-else class="muted">{{ requestId ? '请重新选择原脚本' : '尚未选择脚本' }}</p>
    </label>
    <p v-if="requestId" class="request">请求编号 <code>{{ requestId }}</code></p>
    <p v-if="message" role="alert">{{ message }}</p>
    <template #footer>
      <div class="toolbar">
        <el-button v-if="requestId" text :disabled="busy" @click="remember(''); message = '下次提交将创建独立资源。'">
          改为新提交
        </el-button>
        <el-button v-else :disabled="busy" @click="open = false">取消</el-button>
        <el-button v-if="requestId" :disabled="busy" @click="lookup()">核对登记</el-button>
        <el-button type="primary" :loading="busy" :disabled="!script" @click="submit">
          {{ requestId ? '重发原请求' : '确认上传' }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.picker { display: flex; position: relative; align-items: center; gap: 12px; padding: 14px; margin: 16px 0 6px; border: 1px dashed var(--el-border-color); border-radius: 6px }
.picker:focus-within, .picker:hover { border-color: var(--accent) }
.picker span { flex-shrink: 0; color: var(--text); background: var(--el-fill-color); padding: 7px 12px; border-radius: 4px }
.picker input { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; cursor: pointer }
p { overflow-wrap: anywhere }
.request, .muted { font-size: 12px; color: var(--muted) }
.request, [role=alert] { margin-top: 12px }
[role=alert] { color: var(--yellow) }
.toolbar { justify-content: flex-end }
</style>
