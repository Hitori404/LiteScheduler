<script setup lang="ts">
import { color, owner, state, type Cluster } from './cluster'
defineProps<{ data:Cluster, focus?:string, detailed?:boolean }>()
</script>
<template>
  <div v-if="data.databaseAvailable">
    <div class="toolbar summary">
      <slot />
      <span v-for="label in ['有效持有','待交接','已过期','未分配']" :key="label">
        {{ label }} <b>{{ data.shards.filter(s => state(s) === label).length }}</b>
      </span>
    </div>
    <div class="tiles" :class="{ detailed }">
      <div v-for="s in data.shards" :key="s.shardId" :style="{ '--tile':color(data,s) }"
        :class="{ dim:focus && focus !== owner(data,s.ownerId) }" :title="[s.ownerId, state(s)].join(' · ')">
        <b>{{ String(s.shardId).padStart(2,'0') }}</b>
        <span>{{ owner(data,s.ownerId) || (s.ownerId ? '历史节点' : '—') }}</span>
        <small v-if="detailed || state(s) !== '有效持有'">{{ state(s) }}</small>
      </div>
    </div>
  </div>
</template>
<style scoped>
.summary { margin:0 0 12px; gap:16px; font-size:13px; color:var(--muted) }
.summary b { color:var(--text) }
.tiles { display:grid; grid-template-columns:repeat(16,minmax(0,1fr)); gap:5px }
.tiles div { display:grid; text-align:center; font-size:12px; color:var(--tile); background:color-mix(in srgb,var(--tile) 10%,transparent); padding:6px 1px; border-radius:4px; border-top:2px solid }
.tiles b { font:600 15px/1.6 Consolas,monospace }
.tiles small { font-size:11px }
.tiles.detailed { grid-template-columns:repeat(8,1fr); gap:10px }
.detailed b { font-size:20px }
.dim { opacity:.32 }
@media(max-width:1170px) { .tiles { grid-template-columns:repeat(8,1fr) } }
@media(max-width:640px) { .tiles, .tiles.detailed { grid-template-columns:repeat(4,1fr) } }
</style>
