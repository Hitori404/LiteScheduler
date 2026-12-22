<script setup lang="ts">
import { Clock3 } from 'lucide-vue-next'
import { formatTime } from '@/utils/time'
import type { Cluster } from './cluster'

defineProps<{ data?:Cluster, error:string, dashboard?:boolean }>()
defineEmits<{ refresh:[] }>()
</script>
<template>
  <div class="toolbar snapshot">
    <span class="muted"><Clock3 :size="13" /> 集群全量 · 上海时间 · {{ data ? formatTime(data.sampledAt) : error ? '采集失败' : '正在采集…' }} · 每 {{ dashboard ? 5 : 2 }} 秒</span>
    <span v-if="error" role="alert">{{ data ? '集群数据已过期 · ' : '' }}{{ error }}</span>
    <span v-if="data && !data.databaseAvailable">数据库缺测，心跳和租约未知</span>
    <span v-if="data && !data.dockerAvailable">Docker 不可用</span>
    <span v-if="data && !data.writable">无可写实例</span>
    <el-button v-if="error || data && (!data.databaseAvailable || !data.dockerAvailable)" link type="primary" @click="$emit('refresh')">重新检查</el-button>
  </div>
</template>
<style scoped>
.snapshot { color:var(--yellow); font-size:13px }
svg { vertical-align:-2px; margin-right:4px }
</style>
