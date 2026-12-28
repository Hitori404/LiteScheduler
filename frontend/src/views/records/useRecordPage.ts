import { computed, type Ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError, get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import { first, validId, values, type Execution, type Message, type Page } from './records'

const size = 20
type Kind = 'executions' | 'messages' | 'failures'

async function history(jobId: string, beforeExecutionId: string | undefined, offline: boolean,
                       signal: AbortSignal): Promise<Page<Execution>> {
  // 切换数据源时仍按执行编号向前读，不能把已读条数当作偏移量。
  const path = '/jobs/' + jobId + '/executions'
  const cursor = { limit: size, beforeExecutionId }
  if (!offline) {
    try {
      return { items: await get<Execution[]>('/api/scheduler' + path, cursor, signal) }
    } catch (err) {
      if (signal.aborted || (err instanceof ApiError && [400, 404].includes(err.status))) throw err
    }
  }
  return { items: await get<Execution[]>('/api' + path, cursor, signal) }
}

export function useRecordPage(kind: Kind, offline: Readonly<Ref<boolean>>) {
  const route = useRoute()
  const router = useRouter()
  const messages = kind === 'messages'
  const failureStatus = computed(() => first(route.query, 'status') === 'FAILED' ? 'FAILED' : 'RETRY_WAIT')
  const page = computed(() => Math.max(1, parseInt(first(route.query, 'page')) || 1))
  const cursors = computed(() => values(route.query, 'cursor'))
  const criteria = computed(() => {
    const q = route.query
    const keys = messages ? ['messageId', 'attemptNo'] : ['jobId', 'executorId']
    const filters = Object.fromEntries([...keys, 'executionId', 'from', 'to', 'batchId']
      .filter(k => first(q, k)).map(k => [k, first(q, k)]))
    return { filters, status: kind === 'failures' ? [failureStatus.value] : values(q, 'status'),
      includeBenchmarks: !messages && first(q, 'includeBenchmarks') === 'true' }
  })

  function list(signal: AbortSignal): Promise<Page<Execution | Message>> {
    const { filters, status, includeBenchmarks } = criteria.value
    const params = { ...filters, status, page: page.value, size }
    if (messages) return get('/api/messages', params, signal)
    if (includeBenchmarks && filters.jobId && validId(filters.jobId) && Object.keys(filters).length === 1
        && !status.length && cursors.value.length === page.value - 1) {
      return history(filters.jobId, cursors.value.at(-1), offline.value, signal)
    }
    return get('/api/executions', { ...params, includeBenchmarks }, signal)
  }

  const query = useQuery(list, 3000, () => JSON.stringify([criteria.value, page.value, cursors.value]))
  const lastPage = computed(() => {
    const result = query.data.value
    return !result || (result.total == null ? result.items.length < size : page.value * size >= result.total)
  })

  function flip(step: -1 | 1) {
    const cursor = [...cursors.value]
    const result = query.data.value
    if (step < 0) {
      if (page.value === 1) return
      cursor.pop()
    } else {
      if (!result || lastPage.value) return
      if (result.total == null) {
        const last = result.items.at(-1)
        if (!last) return
        cursor.push(last.executionId)
      }
    }
    router.push({ query: { ...route.query, cursor: cursor.length ? cursor : undefined, page: String(page.value + step) } })
  }

  return { ...query, page, lastPage, flip, failureStatus }
}
