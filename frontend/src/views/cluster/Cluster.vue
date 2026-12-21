<script setup lang="ts">
import { Server, Crown } from 'lucide-vue-next'
import { formatTime } from '@/utils/time'
import { useCluster, palette, leader, online, held, readiness, owner } from './cluster'
import Snapshot from './Snapshot.vue'
import ShardMap from './ShardMap.vue'
const { data, error, refresh } = useCluster()
</script>
<template>
  <div class="page">
    <Snapshot :data="data" :error="error" @refresh="refresh" />
    <template v-if="data">
      <section class="panel">
        <div class="panel-head">
          <h2>实例拓扑 · {{ online(data) ?? '—' }} 个存活节点</h2>
          <div class="toolbar"><router-link to="/cluster/schedulers">管理调度器</router-link><router-link to="/cluster/executors">查看执行器</router-link></div>
        </div>
        <div class="toolbar lease">
          <Crown :size="19" /> Leader
          <template v-if="data.leader?.valid">
            <b>{{ owner(data,data.leader.ownerId) }}</b><code>{{ data.leader.ownerId }}</code>
          </template>
          <span v-else>{{ data.databaseAvailable ? '等待选主' : '未采集' }}</span>
          <span v-if="data.leader">选主任期 {{ data.leader.term }} · 租约截止 {{ formatTime(data.leader.leaseUntil) }}</span>
        </div>
        <div class="instances">
          <router-link v-for="(i,n) in data.instances" :key="i.name"
            :to="{ path:'/cluster/schedulers', query:{ instance:i.name } }" :style="{ '--tone':i.nodeId ? palette[n] : 'var(--muted)' }">
            <div class="toolbar"><Server :size="19" /><b>{{ i.name }}</b><Crown v-if="leader(data,i)" :size="17" /></div>
            <span>{{ readiness(i) }} · {{ i.port }}</span>
            <div>持有分片 <b>{{ i.nodeId && data.databaseAvailable ? held(data,i).length : '—' }}</b></div>
          </router-link>
        </div>
        <p class="muted">节点按有效心跳统计。实例停止后，原节点可能仍有有效心跳或分片租约。</p>
      </section>
      <section class="panel">
        <div class="panel-head"><h3>调度分片</h3><router-link to="/cluster/shards">分片明细</router-link></div>
        <ShardMap :data="data" />
      </section>
    </template>
  </div>
</template>
<style scoped>
.lease { background:#12161e; padding:14px; justify-content:center; border-radius:5px; color:var(--yellow); overflow-wrap:anywhere }
span, p { color:var(--muted); font-size:13px }
.instances { display:grid; grid-template-columns:repeat(auto-fit,minmax(145px,1fr)); gap:12px; margin:22px 0 14px }
.instances a { display:grid; gap:8px; position:relative; color:var(--tone); padding:14px; border:1px solid var(--line); border-radius:5px; background:color-mix(in srgb,var(--tone) 5%,transparent) }
.instances a:hover { border-color:var(--tone) }
.instances a::before { content:''; position:absolute; top:-23px; height:22px; left:50%; border-left:1px dashed }
code { user-select:all }
</style>
