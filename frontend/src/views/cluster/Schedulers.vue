<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { Plus, Crown } from 'lucide-vue-next'
import { write, errorText } from '@/api/http'
import { formatTime } from '@/utils/time'
import { useCluster, container, readiness, heartbeat, leader, held, operation, type Instance, type Action } from './cluster'
import Snapshot from './Snapshot.vue'
import './tables.css'

const { data, error, refresh } = useCluster()
const route = useRoute()
const available = computed(() => data.value?.instances.filter(i => i.allowedActions.includes('start')) || [])
const allRunning = computed(() => data.value?.instances.every(i => i.containerState === 'running'))
const labels = { start:'启动', stop:'停止', restart:'重启' }
const adding = ref(false)
const action = ref<Action>('start')
const selected = ref<Instance>()
const submitting = ref(false)
const failure = ref('')
const notice = ref('')
const pending = ref<{ name:string, previous:string|null, action:Action }>()
const latest = computed(() => data.value?.instances.find(i => i.name === selected.value?.name))

function allowed(i:Instance, action:Action) {
  const c = data.value
  if (!c?.dockerAvailable || error.value || submitting.value || pending.value ||
      !i.allowedActions.includes(action) || c.instances.some(row => row.operation)) return false
  if (action === 'start') return true
  return c.databaseAvailable && !!i.nodeId && heartbeat(c,i)?.alive &&
    c.instances.some(other => other.nodeId !== i.nodeId && other.ready && heartbeat(c,other)?.alive)
}
const confirmed = computed(() => latest.value && latest.value.nodeId === selected.value?.nodeId && allowed(latest.value,action.value))
function choose(i:Instance, kind:Action) {
  adding.value = false
  selected.value = i
  action.value = kind
}
async function submit() {
  if (!confirmed.value) return
  const { name, nodeId } = selected.value!
  const kind = action.value
  selected.value = undefined
  submitting.value = true
  failure.value = ''
  notice.value = name + ' · 正在提交' + labels[kind] + '请求'
  try {
    await write('POST','/api/instances/' + name + '/actions',kind === 'start' ? { action:kind } : { action:kind, nodeId })
    pending.value = { name, previous:nodeId, action:kind }
    notice.value = name + ' · ' + labels[kind] + '中，等待实例状态确认'
  } catch (err) {
    notice.value = ''
    failure.value = [name, nodeId, labels[kind], errorText(err)].filter(Boolean).join(' · ')
  } finally {
    await refresh()
    submitting.value = false
  }
}

watch(data, c => {
  const p = pending.value
  if (!c || !p) return
  const i = c.instances.find(i => i.name === p.name)
  if (!i || i.operation) return
  const reached = p.action === 'stop' ? ['absent','exited'].includes(i.containerState)
    : i.containerState === 'running' && i.ready && heartbeat(c,i)?.alive && i.nodeId !== p.previous
  notice.value = reached && !i.operationError ? i.name + ' · ' + labels[p.action] + '完成' : ''
  if (!reached && !i.operationError) failure.value = i.name + ' · 暂未确认' + labels[p.action] + '结果，请重新检查'
  pending.value = undefined
})
</script>
<template>
  <div class="page">
    <Snapshot :data="data" :error="error" @refresh="refresh" />
    <template v-if="data">
      <div class="toolbar">
        <h2>调度器节点</h2>
        <span class="muted">{{ allRunning ? '5 个实例均已启动' : '只可启动预配置实例' }}</span>
        <el-button type="primary" :icon="Plus" :disabled="!available.some(i => allowed(i,'start'))" @click="adding=true">添加节点</el-button>
      </div>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="failure" role="alert">{{ failure }} <el-button link @click="refresh()">重新检查</el-button></p>
      <template v-for="i in data.instances" :key="i.name">
        <p v-if="i.operationError" role="alert">{{ i.name }} · {{ i.operationError }} <el-button link @click="refresh()">重新检查</el-button></p>
      </template>
      <section class="panel">
        <div class="snapshot-table">
          <table>
            <thead><tr><th>实例 / 端口</th><th>容器 / HTTP</th><th>就绪 / 角色</th><th>节点编号 / 最近心跳</th><th>持有 / 容量</th><th>操作</th></tr></thead>
            <tbody><tr v-for="i in data.instances" :key="i.name" :class="{ focus:route.query.instance === i.name }">
              <td><strong>{{ i.name }}</strong><small>{{ i.port }}</small></td>
              <td>{{ container[i.containerState] }}<small>{{ i.reachable == null ? '未采集' : i.reachable ? '可达' : '不可达' }}</small></td>
              <td><span :class="{ ready:i.ready, waiting:i.operation || i.ready === false }">{{ readiness(i) }}</span>
                <small v-if="leader(data,i)" class="waiting"><Crown :size="13" /> Leader</small>
                <small v-else>{{ i.nodeId ? '调度节点' : '—' }}</small></td>
              <td><code>{{ i.nodeId || '—' }}</code>
                <small>{{ formatTime(heartbeat(data,i)?.heartbeatAt) }}
                  {{ heartbeat(data,i) ? heartbeat(data,i)?.alive ? '有效' : '心跳失效' : '未采集' }}</small></td>
              <td><router-link v-if="i.nodeId && data.databaseAvailable" :to="{path:'/cluster/shards',query:{ instance:i.name }}">
                {{ held(data,i).length }} / {{ heartbeat(data,i)?.capacity ?? '—' }}</router-link><span v-else>—</span></td>
              <td>
                <span v-if="i.operation" class="waiting">{{ operation[i.operation] }}</span>
                <template v-else-if="i.containerState === 'running'">
                  <el-button link type="danger" :disabled="!allowed(i,'stop')" @click="choose(i,'stop')">停止</el-button>
                  <el-button link type="primary" :disabled="!allowed(i,'restart')" @click="choose(i,'restart')">重启</el-button>
                </template>
                <el-button v-else link type="primary" :disabled="!allowed(i,'start')" @click="choose(i,'start')">启动</el-button>
              </td>
            </tr></tbody>
          </table>
        </div>
        <p class="muted">最后一个可用实例受保护。持有数包含待交接分片，停止实例不会立即释放租约。</p>
      </section>
      <el-dialog v-model="adding" title="添加节点" width="420">
        <div class="toolbar">
          <el-button v-for="i in available" :key="i.name" :disabled="!allowed(i,'start')" @click="choose(i,'start')">{{ i.name }} · {{ i.port }}</el-button>
          <span v-if="!available.length">暂无可启动的实例</span>
        </div>
      </el-dialog>
      <el-dialog :model-value="!!selected" width="460" :title="labels[action] + '实例'" @close="selected=undefined">
        <template v-if="latest">
          <h3>{{ latest.name }} · {{ latest.port }} · {{ readiness(latest) }}</h3>
          <template v-if="action !== 'start'">
            <p>{{ leader(data,latest) ? 'Leader' : '非 Leader' }} · 持有 {{ held(data,latest).length }} 个分片</p>
            <code>{{ latest.nodeId }}</code>
            <p>将中断该实例的调度、分发、执行、恢复和 HTTP 服务。其他节点需等待原租约到期才能接管。</p>
          </template>
          <p v-else>启动后将等待应用就绪和有效心跳，分片由 Leader 分配。</p>
        </template>
        <p v-if="!confirmed" role="alert">节点身份或可用状态已变化，请重新检查。</p>
        <template #footer>
          <el-button @click="selected=undefined">取消</el-button>
          <el-button :disabled="!confirmed" :type="action === 'start' ? 'primary' : 'danger'" @click="submit">确认{{ labels[action] }}</el-button>
        </template>
      </el-dialog>
    </template>
  </div>
</template>

<style scoped>
small { display:block; color:var(--muted); margin-top:5px; font-size:12px }
h2 + span { margin-right:auto }
.ready { color:var(--green) }
.waiting { color:var(--yellow) }
p { margin-top:10px; line-height:1.8; overflow-wrap:anywhere }
.muted { font-size:13px }
[role=alert] { color:var(--red) }
[role=status] { color:var(--accent) }
td:last-child,th:last-child { position:sticky; right:0; background:var(--panel) }
.focus { background:#203452 }
</style>
