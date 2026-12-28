<script setup lang="ts">
import { computed, ref } from 'vue'
import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { validId } from '@/utils/id'
import type { ResourcePage } from '../resources/resources'
import type { programDraft } from './jobs'

defineProps<{ disabled: boolean }>()
const program = defineModel<ReturnType<typeof programDraft>>({ required: true })
const search = ref(program.value.resourceId)
const key = ref(search.value)
const page = ref(1)
const size = 5
const { data, error, loading, refresh } = useQuery(signal => get<ResourcePage>('/api/resources', {
  ...(validId(key.value) ? { resourceId: key.value } : { fileName: key.value || undefined }),
  readyOnly: true, page: page.value, size
}, signal), 0, () => [key.value, page.value])
const ready = computed(() => data.value?.items.filter(item => item.status === 'READY') ?? [])

function find() {
  const value = search.value.trim()
  if (key.value === value && page.value === 1) void refresh()
  key.value = value
  page.value = 1
}
</script>

<template>
  <section class="settings">
    <div class="row">
      <b>可用脚本</b>
      <span v-if="program.resourceId" class="chosen">已选 #{{ program.resourceId }}</span>
      <small v-else>按资源编号绑定</small>
    </div>
    <form class="row" @submit.prevent="find">
      <el-input v-model="search" placeholder="文件名或资源编号" aria-label="查找可用脚本" clearable @clear="find" />
      <el-button native-type="submit" :loading="loading">查找</el-button>
    </form>
    <div v-if="error" role="alert">{{ error }} <el-button link @click="refresh">重试</el-button></div>
    <small v-else-if="!loading && !ready.length">未找到可用脚本，请在资源中心核对准备结果。</small>
    <div v-else class="choices">
      <button v-for="item in ready" :key="item.resourceId" type="button" :disabled="disabled || loading"
              :aria-pressed="program.resourceId === item.resourceId" @click="program.resourceId=item.resourceId">
        {{ item.fileName }} #{{ item.resourceId }}
      </button>
    </div>
    <div v-if="data && (data.total > size || page > 1)" class="row pages">
      <el-button link :disabled="page === 1" @click="page--">上页</el-button>
      第 {{ page }} 页
      <el-button link :disabled="page * size >= data.total" @click="page++">下页</el-button>
    </div>
    <div class="row">
      <b>固定参数</b>
      <el-button link type="primary" :disabled="disabled" @click="program.arguments.push('')">添加参数</el-button>
    </div>
    <small>按顺序传入，每项保留原样，包括空格和空字符串。参数会显示在执行记录中，请勿填写密钥。</small>
    <div v-for="(_, index) in program.arguments" :key="index" class="row">
      <span>{{ index+1 }}</span>
      <el-input v-model="program.arguments[index]" type="textarea" :autosize="{minRows:1,maxRows:4}"
                :aria-label="'参数 ' + (index+1)" :disabled="disabled" placeholder="留空会传入空字符串" />
      <el-button link :disabled="disabled" @click="program.arguments.splice(index,1)">移除</el-button>
    </div>
    <div class="row">
      <b>最长运行时间（秒）</b>
      <el-input-number v-model="program.timeoutSeconds" aria-label="最长运行时间" :disabled="disabled"
                       :min="1" :max="2147483647" :precision="0" />
    </div>
    <small>从领取起算，包含取件和准备时间。</small>
    <div class="row">
      <b>尝试上限（含首次）</b>
      <el-radio-group v-model="program.maxAttempts" :disabled="disabled">
        <el-radio-button :value="1">不重试</el-radio-button>
        <el-radio-button :value="2">2 次</el-radio-button>
        <el-radio-button :value="3">3 次</el-radio-button>
      </el-radio-group>
    </div>
    <el-alert v-if="program.maxAttempts > 1" type="warning" :closable="false">
      结果未确认时重试可能重复发送邮件等。请确认脚本可安全重复执行。
    </el-alert>
  </section>
</template>

<style scoped>
.settings { display: grid; gap: 10px; min-width: 0 }
.row { display: flex; align-items: center; justify-content: space-between; gap: 10px }
.row:has(b) { flex-wrap: wrap; margin-top: 8px }
.choices { display: grid; gap: 5px }
.choices button { border: 1px solid var(--line); border-radius: 5px; padding: 9px 12px; color: var(--text); background: transparent; cursor: pointer; font: inherit; text-align: left; overflow-wrap: anywhere }
.choices button[aria-pressed=true], .choices button:hover { border-color: var(--accent); color: var(--accent); background: color-mix(in srgb, var(--accent) 6%, transparent) }
.chosen { color: var(--accent) }
small, .pages { color: var(--muted); font-size: 12px; line-height: 1.6 }
[role=alert] { color: var(--red) }
</style>
