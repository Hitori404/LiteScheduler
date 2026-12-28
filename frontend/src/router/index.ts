import { defineComponent, h, type Component } from 'vue'
import { createRouter, createWebHashHistory, RouterLink } from 'vue-router'
import { LayoutDashboard, CalendarClock, FolderCode, ScrollText, Network, Activity, Gauge } from 'lucide-vue-next'

function page(title: string, path: string, view: string) {
  return { title, path, view }
}

export const groups = [
  { name: '数据概览', icon: LayoutDashboard, pages: [
    page('数据概览', '/dashboard', 'dashboard/Dashboard')
  ] },
  { name: '任务管理', icon: CalendarClock, pages: [
    page('任务列表', '/jobs', 'jobs/Jobs'),
    page('Cron 表达式配置', '/cron', 'jobs/Cron')
  ] },
  { name: '资源中心', icon: FolderCode, pages: [
    page('资源中心', '/resources', 'resources/Resources')
  ] },
  { name: '调度记录', icon: ScrollText, pages: [
    page('执行记录', '/executions', 'records/Executions'),
    page('消息分发记录', '/messages', 'records/Messages'),
    page('失败与重试', '/failures', 'records/Failures')
  ] },
  { name: '集群管理', icon: Network, pages: [
    page('集群概览', '/cluster', 'cluster/Cluster'),
    page('调度器节点', '/cluster/schedulers', 'cluster/Schedulers'),
    page('执行器节点', '/cluster/executors', 'cluster/Executors'),
    page('分片分配', '/cluster/shards', 'cluster/Shards')
  ] },
  { name: '系统监控', icon: Activity, pages: [
    page('调度监控', '/monitor/scheduling', 'monitor/Scheduling'),
    page('消息队列监控', '/monitor/queue', 'monitor/Queue')
  ] },
  { name: '压测中心', icon: Gauge, pages: [
    page('在线压测', '/benchmarks/isolated', 'benchmarks/Isolated'),
    page('集群压测', '/benchmarks/cluster', 'benchmarks/ClusterBenchmark'),
    page('压测报告', '/benchmarks/reports', 'benchmarks/Reports')
  ] }
]

const views = import.meta.glob<Component>('../views/**/*.vue', { import: 'default' })
const unavailable = defineComponent(() => () => h('div', { class: 'panel' }, '当前版本暂不支持'))
const missing = defineComponent(() => () => h('div', { class: 'panel' }, [
  h('h2', '页面不存在'), h(RouterLink, { to: '/dashboard' }, () => '返回概览')
]))

export const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', redirect: '/dashboard' },
    ...groups.flatMap(group => group.pages.map(({ path, title, view }) => ({
      path, name: title, meta: { group: group.name },
      component: views['../views/' + view + '.vue'] ?? unavailable
    }))),
    { path: '/:pathMatch(.*)*', name: '页面不存在', component: missing }
  ],
  scrollBehavior: (to, from, position) => position || (to.path !== from.path ? { top: 0 } : false)
})
