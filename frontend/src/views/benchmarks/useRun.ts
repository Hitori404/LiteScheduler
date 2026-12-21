import { computed, ref, shallowRef, watch, onUnmounted } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { finished, type Mode, type Run } from './model'

export function useRun(mode: Mode) {
  const router = useRouter()
  const route = useRoute()
  const runId = computed(() => String(route.query.runId || ''))
  const run = shallowRef<Run>()
  const connection = ref('')
  const path = computed(() => '/api/benchmarks/' + encodeURIComponent(runId.value))
  const visible = ref(!document.hidden)
  function visibility() { visible.value = !document.hidden }
  document.addEventListener('visibilitychange', visibility)
  onUnmounted(() => document.removeEventListener('visibilitychange', visibility))
  watch(runId, () => {
    run.value = undefined
    connection.value = ''
  })
  const snapshot = useQuery(async signal => {
    if (!runId.value) return get<Partial<Run>>('/api/benchmarks', { mode }, signal)
    const r = await get<Run>(path.value, {}, signal)
    if (r.runId !== runId.value || r.mode !== mode) throw new Error('运行编号与当前环境不匹配')
    return r
  }, () => connection.value === '正在重连' ? 3000 : 0, () => runId.value)

  function track(id: string) {
    if (route.path === '/benchmarks/' + mode) void router.replace({ query: { runId: id } })
  }

  function accept(next: Run) {
    if (next.runId !== runId.value || next.mode !== mode || finished(run.value)) return
    if (!run.value || next.sequence > run.value.sequence) run.value = next
  }

  watch([snapshot.data, visible], ([r, shown], _, cleanup) => {
    if (!shown || !r?.runId) return
    if (!runId.value) return track(r.runId)
    accept(r as Run)
    if (!run.value || finished(run.value)) {
      connection.value = ''
      return
    }
    const source = new EventSource(path.value + '/events')
    const disconnect = () => {
      source.close()
      connection.value = '正在重连'
    }
    source.onopen = () => { connection.value = '实时连接' }
    source.onerror = disconnect
    source.onmessage = event => {
      try { accept(JSON.parse(event.data)) }
      catch { disconnect() }
      if (finished(run.value)) {
        source.close()
        connection.value = ''
      }
    }
    cleanup(() => source.close())
  })

  return { runId, run, path, snapshot, connection, track }
}
