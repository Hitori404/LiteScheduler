import { ApiError, get } from '@/api/http'

export interface Settings {
  executionMode?: 'SIMULATED' | 'PYTHON'
  resourceId?: string | null
  arguments?: string[] | null
  timeoutSeconds?: number | null
  maxAttempts?: number
}

export function programDraft(job?: Settings) {
  return {
    python: job?.executionMode === 'PYTHON',
    resourceId: job?.resourceId ?? '',
    arguments: [...(job?.arguments ?? [])],
    timeoutSeconds: job?.timeoutSeconds ?? 300,
    maxAttempts: job?.resourceId ? job.maxAttempts ?? 1 : 1,
  }
}

export function programBody(draft: ReturnType<typeof programDraft>, job?: Settings) {
  const { python, ...settings } = draft
  if (python) return { executionMode: 'PYTHON', ...settings }
  return job?.resourceId ? { executionMode: 'SIMULATED' } : {}
}

export interface Job extends Settings {
  jobId: string
  jobName: string
  enabled: boolean
  cronExpression: string
  nextFireTime: string
  version: string | number
  batchId?: string
  shardId?: number
}
export interface Cluster {
  writable?: boolean
  instances?: { reachable?: boolean, ready?: boolean }[]
}
export type Action = { mode: 'edit' | 'pause' | 'resume', job: Job } | { mode: 'create', cron?: string }

export const endpoint = '/api/scheduler/jobs'
export const size = 20
interface Filters {
  keyword: string
  resourceId: string
  jobId: string
  enabled: string
  includeBenchmarks: boolean
  batchId: string
}

export async function listJobs(filters: Filters, page: number, cursor: string | undefined, signal: AbortSignal) {
  const { keyword, jobId, enabled, includeBenchmarks, batchId, resourceId } = filters
  const params = { keyword: keyword || undefined, jobId: jobId || undefined, enabled: enabled || undefined,
    resourceId: resourceId || undefined, includeBenchmarks, batchId: batchId || undefined, page, size }
  try {
    if (!cursor) return await get<{items: Job[], total: number}>('/api/jobs', params, signal)
  } catch (error) {
    if (!(error instanceof ApiError) || ![404, 501].includes(error.status)) throw error
    if (keyword || jobId || enabled || batchId || resourceId || page > 1) {
      throw new Error('当前版本暂不支持全库筛选。请重置条件，查看调度实例的原始列表。')
    }
  }
  const items = await get<Job[]>(endpoint, { limit: size, afterJobId: cursor }, signal)
  return { items, total: null }
}
