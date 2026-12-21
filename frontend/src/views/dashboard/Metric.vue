<script setup lang="ts">
import { ArrowUpRight } from 'lucide-vue-next'
import type { Component } from 'vue'
import type { RouteLocationRaw } from 'vue-router'

defineProps<{ icon: Component, label: string, value?: string | number | null, color: string, to?: RouteLocationRaw }>()
</script>

<template>
  <component :is="to ? 'router-link' : 'article'" :to="to" class="panel metric" :style="{ '--tone': color }">
    <span class="name"><component :is="icon" :size="17" />{{ label }}</span>
    <ArrowUpRight v-if="to" :size="16" class="go" />
    <strong :class="{ compact: String(value).length > 9 }">{{ value ?? '—' }}</strong>
    <span class="muted"><slot /></span>
  </component>
</template>

<style scoped>
.metric { position: relative; padding-block: 14px; color: var(--text); overflow: hidden; background-image: radial-gradient(ellipse at 100% 100%, color-mix(in srgb, var(--tone) 9%, transparent), transparent 75%) }
a.metric:hover { border-color: var(--tone) }
.name { display: flex; align-items:center; gap:8px; font-size:13px; color:#cbd3e1 }
.name svg { color:var(--tone) }
.go { position:absolute; right:14px; top:16px; color:var(--muted) }
strong { display:block; color:var(--tone); font: 600 32px/1.25 "Segoe UI",sans-serif; margin:4px 0; overflow-wrap:anywhere }
strong.compact { font-size:16px; line-height:40px }
.muted { font-size:12px }
@media(max-width:570px) { .go {display:none} .metric {padding:11px} strong { font-size:26px } }
</style>
