<script setup lang="ts">
import { computed } from 'vue'
import { graphic } from 'echarts/core'
import Chart from './Chart.vue'

const props = defineProps<{
  labels: string[]
  unit: string
  series: { name: string, color: string, values: (number | null)[] }[]
  interactive?: boolean
}>()
defineEmits<{ select: [index: number] }>()
const option = computed(() => ({
  tooltip: {
    trigger:'axis', confine:true, backgroundColor:'#212a37', borderColor:'#435169',
    textStyle:{ color:'#e8eaf0' }, valueFormatter:(value: number | null) => value == null ? '缺测' : value + ' ' + props.unit
  },
  legend:{ top:0, right:0, itemWidth:14, itemHeight:7, textStyle:{ color:'#bbc7d8' } },
  grid:{ left:42, right:18, top:43, bottom:27 },
  xAxis:{ type:'category', data:props.labels, axisLabel:{ color:'#99a5b7', hideOverlap:true },
    axisLine:{lineStyle:{ color:'#39414e' }}, axisTick:{show:false} },
  yAxis:{ type:'value', minInterval:1, axisLabel:{ color:'#99a5b7' }, splitLine:{ lineStyle:{color:'#303743',type:'dashed'} } },
  series: props.series.map(({name,color,values}, i) => ({
    name, type:'line', color, data:values, symbol:['circle','diamond','triangle'][i],
    cursor:props.interactive ? 'pointer':'default', symbolSize: props.interactive ? 7:6, showAllSymbol:true,
    lineStyle:{ type:i === 1 ? 'dashed':'solid', width:2 },
    areaStyle: i ? undefined : { color:new graphic.LinearGradient(0,0,0,1,[
      { offset:0,color:color + '70' }, { offset:1, color:color + '05' }
    ]) }
  }))
}))
</script>
<template>
  <Chart :option="option" :label="series.map(s => s.name).join('、') + '趋势'" @select="$emit('select',$event)" />
</template>
