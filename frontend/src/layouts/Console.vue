<script setup lang="ts">
import { nextTick, ref, watch, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ChevronDown, ChevronRight, PanelLeft, X, Server, House } from 'lucide-vue-next'
import { groups } from '@/router'
import RefreshStatus from './RefreshStatus.vue'

const route = useRoute()
const router = useRouter()
const narrow = matchMedia('(max-width: 960px)')
const collapsed = ref(narrow.matches)
const expanded = ref(new Set(groups.map(g => g.name)))
const tabs = ref([{ path: '/dashboard', title: '数据概览', url: '/dashboard' }])
let recent = ['/dashboard']
const tabBar = ref<HTMLElement>()
const resize = () => { collapsed.value = narrow.matches }
narrow.addEventListener('change', resize)
onUnmounted(() => narrow.removeEventListener('change', resize))

function toggle(group: string) {
  if (collapsed.value || !expanded.value.has(group)) expanded.value.add(group)
  else expanded.value.delete(group)
  collapsed.value = false
}

watch(() => route.fullPath, async url => {
  const { path, name, meta } = route
  if (!name) return
  if (narrow.matches) collapsed.value = true
  const title = String(name)
  document.title = title + ' · LiteScheduler'
  if (meta.group) expanded.value.add(String(meta.group))
  const tab = tabs.value.find(item => item.path === path)
  if (tab) tab.url = url
  else tabs.value.push({ path, title, url })
  recent = [...recent.filter(entry => entry !== path), path]
  await nextTick()
  tabBar.value?.querySelector('[aria-current]')?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
}, { immediate: true })

async function close(path: string) {
  if (route.path === path) {
    const previous = tabs.value.find(tab => tab.path === recent.at(-2))
    if (await router.push(previous?.url ?? '/dashboard')) return
  }
  tabs.value = tabs.value.filter(item => item.path !== path)
  recent = recent.filter(entry => entry !== path)
}
</script>

<template>
  <div class="console" :class="{ collapsed }" @keydown.esc="collapsed = true">
    <div v-if="!collapsed" class="nav-shade" @click="collapsed = true" />
    <aside class="sidebar">
      <RouterLink to="/dashboard" class="brand" title="LiteScheduler">
        <img src="/mark.svg" alt="" width="32" height="32" />
        <span v-if="!collapsed">LiteScheduler</span>
      </RouterLink>
      <nav aria-label="主导航">
        <template v-for="group in groups" :key="group.name">
          <RouterLink v-if="group.pages.length === 1" class="group" :to="group.pages[0].path" :title="group.name" :aria-label="group.name">
            <component :is="group.icon" :size="18" /><span v-if="!collapsed">{{ group.name }}</span>
          </RouterLink>
          <template v-else>
            <button type="button" :aria-label="group.name" :title="group.name" class="group"
              :class="{ selected: group.name === route.meta.group }" :aria-expanded="!collapsed && expanded.has(group.name)"
              @click="toggle(group.name)">
              <component :is="group.icon" :size="18" />
              <template v-if="!collapsed">
                {{ group.name }}<ChevronDown class="chevron" :size="15" />
              </template>
            </button>
            <div v-if="!collapsed && expanded.has(group.name)" class="subnav">
              <RouterLink v-for="entry in group.pages" :key="entry.path" :to="tabs.find(t => t.path === entry.path)?.url ?? entry.path">
                {{ entry.title }}
              </RouterLink>
            </div>
          </template>
        </template>
      </nav>
    </aside>
    <div class="workspace">
      <header class="mast">
        <button type="button" class="icon-button" :aria-label="collapsed ? '展开导航' : '收起导航'" @click="collapsed = !collapsed">
          <PanelLeft :size="18" />
        </button>
        <nav aria-label="当前位置">
          <span v-if="route.meta.group !== route.name">{{ route.meta.group }}</span>
          <ChevronRight v-if="route.meta.group && route.meta.group !== route.name" :size="14" />
          <strong>{{ route.name }}</strong>
        </nav>
        <div class="environment"><Server :size="15" />{{ route.path === '/benchmarks/isolated' ? '隔离环境' : '本机环境' }}</div>
        <RefreshStatus />
      </header>
      <nav ref="tabBar" class="tabs" aria-label="已打开页面">
        <div v-for="tab in tabs" :key="tab.path" :class="{ current: tab.path === route.path }">
          <RouterLink :to="tab.url"><House v-if="tab.path === '/dashboard'" :size="14" />{{ tab.title }}</RouterLink>
          <button v-if="tab.path !== '/dashboard'" type="button" :aria-label="'关闭' + tab.title" @click="close(tab.path)"><X :size="13" /></button>
        </div>
      </nav>
      <main><RouterView /></main>
    </div>
  </div>
</template>
