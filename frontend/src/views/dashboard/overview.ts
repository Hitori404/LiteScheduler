import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'
import type { Execution } from '../records/records'

export interface Bucket {
  from: string
  to: string
  statusCounts: Record<string, number>
}

export interface Overview extends Bucket {
  sampledAt: string
  jobCount: number
  retryWaiting: number
  buckets: Bucket[]
  recentExecutions: Execution[]
}

export function total(bucket?: Bucket) {
  return bucket && Object.values(bucket.statusCounts).reduce((sum, n) => sum + n, 0)
}

export function useOverview(bucket: 'hour' | 'minute') {
  const route = useRoute()
  const router = useRouter()
  const included = computed({
    get: () => route.query.includeBenchmarks === 'true',
    set: value => void router.replace({ query: { ...route.query, includeBenchmarks: String(value) } })
  })
  const result = useQuery(signal => {
    const now = Date.now()
    const range = bucket === 'hour' ? {} : {
      from: new Date(now - 3600000).toISOString(), to: new Date(now).toISOString()
    }
    return get<Overview>('/api/overview', { ...range, bucket, includeBenchmarks: included.value }, signal)
  }, 5000, () => included.value)
  function executions(status?: string | string[], time = result.data.value as Bucket | undefined, executionId?: string) {
    return { path: '/executions', query: {
      includeBenchmarks: String(included.value), from: time?.from, to: time?.to, status, executionId
    } }
  }
  return { ...result, included, executions }
}
