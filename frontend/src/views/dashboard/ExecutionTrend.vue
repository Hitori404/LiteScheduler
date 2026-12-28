<script setup lang="ts">
import { computed } from 'vue'
import { useRouter, type RouteLocationRaw } from 'vue-router'
import { formatTime } from '@/utils/time'
import { total, type Overview, type Bucket } from './overview'
import Trend from './Trend.vue'

const props = defineProps<{ data: Overview, minute?: boolean, target:(status:undefined, time:Bucket) => RouteLocationRaw }>()
const router = useRouter()
const time = (iso: string) => formatTime(iso).slice(11,16)
const labels = computed(() => props.data.buckets.map(b => time(b.from)))
const series = computed(() => {
  const rows = props.data.buckets.map(b => Date.parse(b.from) <= Date.parse(props.data.sampledAt) ? b : null)
  return [
    { name:'执行数', color:'#70acff', values:rows.map(b => b ? total(b)! : null) },
    { name:'成功', color:'#54cc97', values:rows.map(b => b?.statusCounts.SUCCESS ?? null) },
    { name:'最终失败', color:'#fa787f', values:rows.map(b => b?.statusCounts.FAILED ?? null) }
  ]
})
</script>

<template>
  <section class="panel">
    <div class="panel-head">
      <h3>执行趋势</h3>
      <span class="muted">按原定或手动受理时间 · 次 / {{ minute ? '分钟' : '小时' }}</span>
    </div>
    <Trend :labels="labels" :series="series" unit="次" interactive
      @select="router.push(target(undefined,data.buckets[$event]))" />
    <details>
      <summary>分时明细</summary>
      <div class="links">
        <router-link v-for="b of data.buckets" :key="b.from" :to="target(undefined,b)">
          {{ time(b.from) }} – {{ time(b.to) }} · {{ total(b) }} 次
        </router-link>
      </div>
    </details>
  </section>
</template>
<style scoped>
.muted, details { font-size:12px }
summary { cursor:pointer; color:var(--accent) }
.links { display:grid; grid-template-columns:repeat(auto-fill,minmax(144px,1fr)); gap:8px; padding-top:10px; max-height:200px; overflow:auto }
</style>
