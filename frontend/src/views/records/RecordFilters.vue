<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { RotateCcw, Search } from 'lucide-vue-next'
import { formatTime } from '@/utils/time'
import { statuses, messageStatuses, first, validId, values } from './records'

const props = defineProps<{ kind: string }>()
const route = useRoute()
const router = useRouter()
const messages = props.kind === 'messages'
const fields = computed(() => [
  ...(messages ? [['messageId', '消息编号'], ['attemptNo', '尝试编号']] : [['jobId', '计划编号']]),
  ['executionId', '执行编号'],
  ...['executorId', 'batchId'].filter(k => first(route.query, k)).map(k => [k, k === 'executorId' ? '执行器编号' : '批次编号'])
])
const range = messages ? '创建' : '原定触发'
const stateLabel = messages ? '发布状态' : '执行状态'
const filters = ref<Record<string, string>>({})
const enabled = ref(false)
const selected = ref<string[]>([])
const invalid = ref('')
const form = ref<HTMLFormElement>()

watch(() => route.query, q => {
  invalid.value = ''
  filters.value = Object.fromEntries(fields.value.map(([name]) => [name, first(q, name)]))
  for (const name of ['from', 'to']) {
    const time = first(q, name)
    filters.value[name] = time ? formatTime(time).replace(' ', 'T') : ''
  }
  enabled.value = first(q, 'includeBenchmarks') === 'true'
  selected.value = values(q, 'status')
}, { immediate: true })

function apply(reset = false) {
  const query: Record<string, string | string[]> = {}
  if (!reset) {
    for (const [name, label] of fields.value) {
      const value = filters.value[name]?.trim()
      if (!value) continue
      if (['jobId', 'executionId', 'messageId', 'attemptNo'].includes(name) && !validId(value)) {
        invalid.value = label + '须为正整数，最大为 9223372036854775807'
        form.value?.querySelector<HTMLInputElement>('input[name="' + name + '"]')?.focus()
        return
      }
      query[name] = value
    }
    for (const key of ['from', 'to']) {
      const input = filters.value[key]
      if (input) query[key] = new Date(input + '+08:00').toISOString()
    }
    if (query.from && query.to && query.to <= query.from) {
      invalid.value = '结束时间须晚于起始时间'
      form.value?.querySelector<HTMLInputElement>('[name="to"]')?.focus()
      return
    }
    if (selected.value.length && props.kind !== 'failures') query.status = selected.value
    if (enabled.value) query.includeBenchmarks = 'true'
  }
  if (reset) {
    filters.value = {}
    selected.value = []
    enabled.value = false
    invalid.value = ''
  }
  if (props.kind === 'failures' && first(route.query, 'status') === 'FAILED') query.status = 'FAILED'
  router.push({ query })
}
</script>

<template>
  <form ref="form" class="panel record-filters" @submit.prevent="apply()">
    <label v-for="[name,label] in fields" :key="name">{{ label }}
      <el-input v-model="filters[name]" :name="name" :aria-label="label" placeholder="全部" clearable />
    </label>
    <label v-if="kind !== 'failures'">{{ stateLabel }}
      <el-select v-model="selected" :aria-label="stateLabel" multiple collapse-tags collapse-tags-tooltip clearable placeholder="全部状态">
        <el-option v-for="([text], code) in (messages ? messageStatuses : statuses)" :key="code" :label="text" :value="code" />
      </el-select>
    </label>
    <label v-for="(edge,key) in { from: '起始时间', to: '结束时间' }" :key="key" class="record-time">
      {{ range }}{{ edge }}{{ key === 'to' ? '（不含）' : '' }}
      <input v-model="filters[key]" :name="key" :aria-label="range + edge" type="datetime-local" step="1" />
    </label>
    <el-checkbox v-if="!messages" v-model="enabled">包含压测数据</el-checkbox>
    <div class="toolbar">
      <el-button :icon="Search" type="primary" native-type="submit">查询</el-button>
      <el-button :icon="RotateCcw" @click="apply(true)">重置</el-button>
    </div>
    <span v-if="invalid" role="alert">{{ invalid }}</span>
  </form>
</template>

<style scoped>
.record-filters { display:flex; flex-wrap:wrap; gap:14px; align-items:end; padding:16px }
.record-filters > label:not(.el-checkbox) { display:grid; gap:7px; color:var(--muted); font-size:12px; flex:1 0 138px; min-width:0 }
.record-filters > label.record-time { flex-basis:218px }
.record-filters input[type=datetime-local] { font:inherit; font-size:13px; color:var(--text); color-scheme:dark; background:transparent; height:32px; padding:0 8px; border:1px solid var(--line); border-radius:4px; width:100% }
[role=alert] { color:var(--red); width:100% }
</style>
