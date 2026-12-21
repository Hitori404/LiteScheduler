<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { init, use, type EChartsCoreOption, type ECharts } from 'echarts/core'
import { SVGRenderer } from 'echarts/renderers'
import { PieChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'

use([SVGRenderer, PieChart, LineChart, GridComponent, TooltipComponent, LegendComponent])
const props = defineProps<{ option: EChartsCoreOption, label: string }>()
const emit = defineEmits<{ select: [index: number] }>()
const host = ref<HTMLElement>()
let chart: ECharts
let resize: ResizeObserver
function render() {
  chart.setOption({
    animation: false, textStyle: { fontFamily: 'Segoe UI, Microsoft YaHei, sans-serif' }, ...props.option
  }, true)
}
onMounted(() => {
  chart = init(host.value!, undefined, { renderer: 'svg' })
  render()
  chart.on('click', event => emit('select', event.dataIndex))
  resize = new ResizeObserver(() => chart.resize())
  resize.observe(host.value!)
})
watch(() => props.option, render)
onUnmounted(() => { resize.disconnect(); chart.dispose() })
</script>
<template>
  <div ref="host" role="img" :aria-label="label" style="min-width:0;height:218px" />
</template>
