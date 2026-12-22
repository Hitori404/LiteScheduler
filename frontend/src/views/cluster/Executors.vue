<script setup lang="ts">
import { computed } from 'vue'
import { formatTime } from '@/utils/time'
import { useCluster } from './cluster'
import Snapshot from './Snapshot.vue'
import './tables.css'

const { data, error, refresh } = useCluster()
const rows = computed(() => {
  const c = data.value
  if (!c) return []
  const live = c.instances.map(({ name }) => ({
    instance:name, executor:c.executors.find(e => e.instance === name)
  }))
  return live.concat(c.executors.filter(e => !e.instance).map(executor => ({ instance:'历史记录', executor })))
})
</script>

<template>
  <div class="page">
    <Snapshot :data="data" :error="error" @refresh="refresh" />
    <section v-if="data" class="panel">
      <div class="panel-head"><h2>执行器节点</h2><router-link to="/monitor/queue">消息队列监控</router-link></div>
      <div class="snapshot-table">
        <table>
          <thead><tr><th>实例</th><th>执行器编号</th><th>消费者状态</th><th>最近领取</th><th>运行中尝试</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="{ instance, executor:e } in rows" :key="e?.executorId || instance">
              <td>{{ instance }}</td><td><code>{{ e?.executorId || '—' }}</code></td>
              <td>
                <span v-if="e?.consumerState === 'ACTIVE'" style="color:var(--green)">消费中</span>
                <span v-else-if="e?.consumerState === 'INACTIVE'" style="color:var(--yellow)">未连接</span>
                <span v-else class="muted">未采集</span>
              </td>
              <td>{{ formatTime(e?.lastClaimedAt) }}</td><td>{{ e?.running ?? '—' }}</td>
              <td><router-link v-if="e?.executorId" :to="{path:'/executions',query:{executorId:e.executorId,includeBenchmarks:'true'}}">相关执行</router-link></td>
            </tr>
          </tbody>
        </table>
      </div>
      <p class="muted">消费者状态来自实例实时采样。最近领取与运行中尝试来自执行历史，无法据此判断消费者是否在线。</p>
    </section>
  </div>
</template>

<style scoped>
p { margin-top:16px; font-size:13px }
</style>
