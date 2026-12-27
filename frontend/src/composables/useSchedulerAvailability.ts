import { computed } from 'vue'
import { get } from '@/api/http'
import { useQuery } from './useQuery'

export function useSchedulerAvailability(intervalMs = 0) {
  const { data, error, refresh } = useQuery(
    signal => get<{ writable: boolean }>('/api/cluster/writable', {}, signal), intervalMs)
  // 查询失败后不沿用上一次的可写状态。
  const writable = computed(() => error.value ? undefined : data.value?.writable)
  return { writable, error, refresh }
}
