<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { FileCode2, RefreshCw, Search } from 'lucide-vue-next'
import { ElMessage } from 'element-plus'
import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { validId } from '@/utils/id'
import { formatTime } from '@/utils/time'
import { fileSize, statuses, type ProgramResource, type ResourcePage } from './resources'
import UploadScript from './UploadScript.vue'

const route = useRoute()
const router = useRouter()
const saved = ref<ProgramResource>()
const filters = computed(() => ({
  fileName: String(route.query.fileName || ''), resourceId: String(route.query.resourceId || '')
}))
const form = ref({ ...filters.value })
const page = computed(() => Math.max(1, Number(route.query.page) || 1))
watch(filters, value => { form.value = { ...value } })

const { data, loading, error, refresh } = useQuery(signal => get<ResourcePage>('/api/resources', {
  fileName: filters.value.fileName || undefined, resourceId: filters.value.resourceId || undefined, page: page.value
}, signal), refreshInterval, () => route.fullPath)

function refreshInterval(): number {
  return data.value?.items.some(row => row.status === 'PREPARING') ? 5000 : 0
}

function search() {
  const id = form.value.resourceId.trim()
  if (id && !validId(id)) {
    ElMessage.warning('请输入有效的正整数资源编号')
    return
  }
  const query = { fileName: form.value.fileName.trim() || undefined, resourceId: id || undefined }
  if (router.resolve({ query }).fullPath === route.fullPath) void refresh()
  else void router.push({ query })
}

function reset() {
  form.value = { fileName: '', resourceId: '' }
  search()
}

function registered(resource: ProgramResource) {
  saved.value = resource
  void refresh()
}

function turn(delta: number) {
  void router.push({ query: { ...route.query, page: page.value + delta } })
}
</script>

<template>
  <div class="page">
    <section class="panel">
      <form class="toolbar" @submit.prevent="search">
        <el-input v-model="form.fileName" placeholder="文件名" aria-label="文件名" clearable />
        <el-input v-model="form.resourceId" placeholder="资源编号" aria-label="资源编号" inputmode="numeric" clearable />
        <el-button native-type="submit" :icon="Search">查询</el-button>
        <el-button text @click="reset">重置</el-button>
        <div class="upload"><UploadScript @registered="registered" /></div>
      </form>
    </section>
    <el-alert v-if="saved" :type="saved.status === 'READY' ? 'success' : 'error'" @close="saved = undefined">
      已登记 #{{ saved.resourceId }} · {{ saved.fileName }} · {{ statuses[saved.status] }}
      {{ saved.failureReason }}
      <el-button link type="primary" @click="router.push({ query: { resourceId: saved.resourceId } })">按编号定位</el-button>
    </el-alert>
    <section class="panel">
      <header class="panel-head">
        <strong>程序资源 <small v-if="data">共 {{ data.total }} 项</small></strong>
        <el-button :icon="RefreshCw" :loading="loading" @click="refresh">刷新</el-button>
      </header>
      <el-alert v-if="error" type="error" :closable="false">{{ data ? '数据已过期 · ' : '' }}{{ error }}
        <el-button link @click="refresh">重试</el-button>
      </el-alert>
      <div v-if="loading && !data" class="empty muted">正在加载资源…</div>
      <template v-if="data">
        <table v-if="data.items.length">
          <thead><tr><th>文件名 / 资源编号</th><th>程序入口</th><th>文件大小</th><th>准备结果</th><th>提交时间（上海）</th><th>关联</th></tr></thead>
          <tbody>
            <tr v-for="item in data.items" :key="item.resourceId">
              <td><strong>{{ item.fileName }}</strong><small>#{{ item.resourceId }}</small></td>
              <td data-label="程序入口">{{ item.entryPoint }}</td>
              <td data-label="文件大小" :title="item.sizeBytes + ' 字节'">{{ fileSize(item.sizeBytes) }}</td>
              <td data-label="准备结果">
                <span class="status" :class="item.status">{{ statuses[item.status] }}</span>
                <small v-if="item.failureReason">{{ item.failureReason }}</small>
              </td>
              <td data-label="提交时间（上海）">{{ formatTime(item.createdAt) }}</td>
              <td data-label="关联"><router-link :to="{path:'/jobs',query:{resourceId:item.resourceId}}">查看引用计划</router-link></td>
            </tr>
          </tbody>
        </table>
        <div v-else class="empty muted">
          <FileCode2 :size="32" />
          <template v-if="filters.resourceId || filters.fileName || page > 1">
            没有匹配的资源 <el-button link type="primary" @click="reset">重置条件</el-button>
          </template>
          <template v-else>暂无程序资源<small>上传单个 .py 脚本后，可在这里查看准备结果。</small></template>
        </div>
        <footer v-if="page > 1 || data.total > data.size" class="toolbar">
          <el-button :disabled="loading || page <= 1" @click="turn(-1)">上一页</el-button>
          第 {{ page }} 页
          <el-button :disabled="loading || page * data.size >= data.total" @click="turn(1)">下一页</el-button>
        </footer>
      </template>
    </section>
  </div>
</template>

<style scoped>
.toolbar .upload { margin-left: auto }
small { color: var(--muted); font-size: 12px; font-weight: 400 }
.panel-head small { margin-left: 8px }
.empty { display: grid; justify-items: center; gap: 8px; padding: 58px 12px }
table { width: 100%; text-align: left; border-collapse: collapse; font-size: 13px }
th, td { padding: 13px 14px; border-bottom: 1px solid var(--line); overflow-wrap: anywhere }
th { color: var(--muted); background: #859abe0c; white-space: nowrap }
td:nth-child(3), td:last-child { white-space: nowrap }
td small { display: block; margin-top: 4px }
.status { white-space: nowrap; color: var(--yellow) }
.status::before { content: ''; display: inline-block; width: 7px; height: 7px; border-radius: 50%; background: currentColor; margin-right: 6px }
.READY { color: var(--green) }
.FAILED { color: var(--red) }
footer { justify-content: flex-end; padding-top: 16px }
@media (min-width: 601px) {
  .toolbar .el-input { flex: 1 1 130px; min-width: 130px }
}
@media (max-width: 760px) {
  thead { display: none }
  table, tbody, tr, td { display: block }
  tr { padding: 10px 0; border-top: 1px solid var(--line) }
  td { padding: 4px; border: none }
  td[data-label] { display: grid; grid-template-columns: 112px minmax(0, 1fr); gap: 0 6px }
  td[data-label]::before { content: attr(data-label); color: var(--muted) }
  td[data-label] small { grid-column: 2 }
}
@media (max-width: 360px) {
  .toolbar { gap: 6px }
  .toolbar .el-button { padding: 8px }
  td[data-label] { grid-template-columns: 104px minmax(0, 1fr) }
}
</style>
