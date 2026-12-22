<script setup lang="ts">
import { metric, workload, drain, anomalies, type Metrics } from './model'
defineProps<{ rounds?: Metrics[] }>()
</script>

<template>
  <section v-if="rounds?.length" class="panel">
    <div class="panel-head"><h3>正式轮次 · {{ rounds.length }} 组</h3><span class="muted">不含预热</span></div>
    <div class="scroll">
      <table>
        <thead><tr><th>分发间隔 / 负载 / 实例 / 轮次</th><th>对账</th><th>每秒成功</th><th>成功 / 预期</th><th>启动样本</th>
          <th>启动 P99</th><th>峰值积压</th><th>排空耗时</th><th>调度 P99</th><th>发布确认 P99</th></tr></thead>
        <tbody>
          <template v-for="(m, i) in rounds" :key="i">
            <tr>
              <td>{{ workload(m) }}</td><td :style="{color: m.ok ? 'var(--green)' : 'var(--red)'}">{{ m.ok ? '通过' : '未通过' }}</td>
              <td>{{ metric(m.completedPerSecond) }}</td><td>{{ metric(m.completed) }} / {{ metric(m.expected) }}</td>
              <td>{{ metric(m.started) }}</td><td>{{ metric(m.startP99, ' ms') }}</td>
              <td>{{ metric(m.peakBacklog) }}</td><td>{{ drain(m) }}</td><td>{{ metric(m.scheduleP99, ' ms') }}</td><td>{{ metric(m.confirmP99, ' ms') }}</td>
            </tr>
            <tr v-if="!m.ok && anomalies(m)"><td colspan="10" class="issues">{{ anomalies(m) }}</td></tr>
          </template>
        </tbody>
      </table>
    </div>
  </section>
</template>

<style scoped>
.scroll { overflow: auto; max-height: 420px; }
table { border-spacing: 0; width: 100%; white-space: nowrap; font-size: 13px; }
th, td { text-align: left; padding: 9px; border-bottom: 1px solid var(--line); }
th { position: sticky; top: 0; color: var(--muted); background: #202530; }
.issues { color: var(--red); white-space: normal; overflow-wrap: anywhere; max-width: 60vw; }
</style>
