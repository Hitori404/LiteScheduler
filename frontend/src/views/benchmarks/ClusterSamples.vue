<script setup lang="ts">
import { formatTime } from '@/utils/time'
import { metric, type ClusterSample } from './model'

defineProps<{ samples?: ClusterSample[] }>()
</script>

<template>
  <section v-if="samples?.length" class="panel">
    <h3>集群变化</h3>
    <p class="muted">按存活节点统计可调度分片，排除交接中和已过期的租约。保留各次分配的首尾采样，最多 60 条。</p>
    <div class="history">
      <table>
        <thead><tr><th>采样时间</th><th>实例数</th><th>节点 × 有效分片数</th><th>到期积压</th><th>累计每秒成功数</th></tr></thead>
        <tbody>
          <tr v-for="sample in samples" :key="sample.sampledAt">
            <td>{{ formatTime(sample.sampledAt) }}</td>
            <td>{{ sample.nodes }}</td>
            <td><div v-for="(count, node) in sample.shardsByNode" :key="node">{{ node }} × {{ count }}</div></td>
            <td>{{ metric(sample.backlog) }}</td>
            <td>{{ metric(sample.completedPerSecond) }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<style scoped>
.history { overflow: auto; max-height: 380px; }
table { width: 100%; border-spacing: 0; min-width: 650px; }
th, td { text-align: left; padding: 8px; border-bottom: 1px solid var(--line); overflow-wrap: anywhere; }
th { position: sticky; top: 0; background: var(--panel); color: var(--muted); }
</style>
