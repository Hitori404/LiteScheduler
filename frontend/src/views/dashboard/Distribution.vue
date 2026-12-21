<script setup lang="ts">
import { computed } from 'vue'
import { useRouter, type RouteLocationRaw } from 'vue-router'
import { statuses } from '../records/records'
import { total, type Overview } from './overview'
import Chart from './Chart.vue'

const props = defineProps<{ data: Overview, target: (status: string) => RouteLocationRaw }>()
const router = useRouter()
const colors = { SUCCESS:'#54cc97', RUNNING:'#70acff', WAITING:'#edbe65', RETRY_WAIT:'#bc9af8', FAILED:'#fa787f', CANCELLED:'#77869a' }
const slices = computed(() => Object.entries(colors).map(([code,color]) => ({
  code, itemStyle: { color }, name: statuses[code][0], value: props.data.statusCounts[code]
})))
const option = computed(() => ({
  tooltip: { trigger: 'item', confine: true, formatter: '{b} · {c} 次 ({d}%)', backgroundColor:'#252e3b', textStyle:{ color:'#fff' } },
  series: [{ type:'pie', radius:['67%','88%'], label:{show:false}, padAngle:1, stillShowZeroSum:false,
    itemStyle:{ borderRadius:3 }, data:slices.value }]
}))
function select(index: number) {
  void router.push(props.target(slices.value[index].code))
}
</script>

<template>
  <section class="panel">
    <div class="panel-head"><h3>状态分布</h3><span class="muted">今日 · 次</span></div>
    <div class="distribution">
      <div class="donut">
        <Chart :option="option" label="今日执行状态占比" @select="select" />
        <span><strong>{{ total(data) }}</strong>执行总数</span>
      </div>
      <div>
        <router-link v-for="s in slices" :key="s.code" :to="target(s.code)">
          <i :style="{ background:s.itemStyle.color }" />{{ s.name }} <b>{{ s.value }}</b>
        </router-link>
      </div>
    </div>
  </section>
</template>

<style scoped>
.distribution { display:grid; grid-template-columns:minmax(0,1.4fr) minmax(118px,1fr); gap:12px; align-items:center; font-size:13px }
.donut { position:relative; min-width:0 }
.donut span { position:absolute; inset:0; display:grid; align-content:center; text-align:center; pointer-events:none; color:var(--muted); font-size:12px }
strong { font-size:24px; color:var(--text) }
a { display:flex; align-items:center; gap:8px; padding:6px; color:#cbd3e1; border-radius:4px }
a:hover { background:#242b36 }
i { width:8px; height:8px; border-radius:2px }
b { margin-left:auto; color:var(--text) }
</style>
