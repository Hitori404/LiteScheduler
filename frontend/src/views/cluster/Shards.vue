<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { formatTime } from '@/utils/time'
import { useCluster, owner, state, color } from './cluster'
import Snapshot from './Snapshot.vue'
import ShardMap from './ShardMap.vue'
import './tables.css'

const { data, error, refresh } = useCluster()
const route = useRoute()
const router = useRouter()
const focus = computed(() => data.value?.instances.find(i => i.name === route.query.instance)?.name)
const rows = computed(() => data.value?.shards.filter(s => !focus.value || owner(data.value!,s.ownerId) === focus.value))
</script>
<template>
  <div class="page">
    <Snapshot :data="data" :error="error" @refresh="refresh" />
    <template v-if="data?.databaseAvailable">
      <section class="panel">
        <div class="panel-head">
          <h2>分片分配</h2>
          <div class="toolbar">
            <el-button v-for="name in ['', ...data.instances.map(i=>i.name)]" :key="name"
              :type="(focus || '') === name ? 'primary':'default'" @click="router.replace({ query:{ instance:name || undefined } })">{{ name || '全部' }}</el-button>
          </div>
        </div>
        <ShardMap :data="data" :focus="focus" detailed />
      </section>
      <section class="panel">
        <div class="panel-head"><h3>租约明细</h3><span class="muted">待交接分片停止接收新工作，原租约到期后才能接管。</span></div>
        <div class="snapshot-table">
          <table>
            <thead><tr><th>分片</th><th>实例</th><th>持有者编号</th><th>分片任期</th><th>租约截止</th><th>状态</th></tr></thead>
            <tbody><tr v-for="s in rows" :key="s.shardId">
              <td>{{ s.shardId }}</td><td>{{ owner(data,s.ownerId) || '—' }}</td><td><code>{{ s.ownerId || '—' }}</code></td>
              <td>{{ s.epoch }}</td><td>{{ formatTime(s.leaseUntil) }}</td><td :style="{ color:color(data,s) }">{{ state(s) }}</td>
            </tr></tbody>
          </table>
          <p v-if="!rows?.length">当前实例没有关联分片</p>
        </div>
      </section>
    </template>
  </div>
</template>
