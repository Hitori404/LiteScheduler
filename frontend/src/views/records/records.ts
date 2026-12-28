import type { LocationQuery } from 'vue-router'
import type { Settings } from '../jobs/jobs'

export interface Execution extends Settings {
  executionId: string
  jobId: string
  jobName: string
  status: string
  scheduledTime: string | null
  triggeredAt?: string
  triggerType?: 'MANUAL' | 'SCHEDULED'
  currentAttempt: number
  nextRetryTime?: string | null
  lastError?: string | null
}

export interface Page<T> {
  items: T[]
  total?: number
}

export interface Message {
  messageId: string
  executionId: string
  attemptNo: number
  status: string
  failureCount: number
  lastError?: string | null
  createdAt: string
  nextSendAt?: string | null
  sentAt?: string | null
}

export interface AttemptFile {
  fileId: string
  kind: 'STDOUT' | 'STDERR' | 'ARTIFACT'
  fileName: string
  sizeBytes: number
  status: 'PENDING' | 'READY' | 'EXPIRED' | 'LOST' | 'DAMAGED'
  expiresAt: string
  preview: string | null
  truncated: boolean
  incomplete: boolean
}

export interface AttemptOutput {
  attemptNo: number
  collecting: boolean
  reason: string | null
  files: AttemptFile[]
}

export interface Attempt {
  attemptNo: number
  claimedAt: string
  finishedAt?: string | null
  result?: string | null
  errorMessage?: string | null
  executorId?: string
  nodeId?: string | null
  exitCode?: number | null
  startedAt?: string | null
  endedAt?: string | null
  attemptDurationMillis?: number | null
  durationMillis?: number | null
  messageId?: string
}

export const messageStatuses: Record<string, [string, string]> = {
  PENDING: ['待发', 'yellow'],
  CLAIMED: ['领取中', 'accent'],
  SENT: ['已确认发布', 'green'],
}

export const statuses: Record<string, [string, string]> = {
  WAITING: ['排队', 'yellow'],
  RUNNING: ['运行中', 'accent'],
  RETRY_WAIT: ['等待重试', 'yellow'],
  SUCCESS: ['成功', 'green'],
  FAILED: ['最终失败', 'red'],
  CANCELLED: ['已取消', 'muted'],
}

export function values(q: LocationQuery, name: string) {
  return [q[name]].flat().filter((v): v is string => !!v)
}

export function first(q: LocationQuery, name: string) {
  return values(q, name)[0] || ''
}

export { validId } from '@/utils/id'

export function messagesFor(executionId: string, attemptNo: number, origin: string) {
  return { path: '/messages', query: { executionId, attemptNo, origin } }
}
