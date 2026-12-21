export type Mode = 'isolated' | 'cluster'
export interface Metrics {
  round?: number
  interval?: number
  shape?: string
  nodes?: number
  due?: number
  scheduled?: number
  sent?: number
  completed?: number
  backlog?: number
  registered?: number
  failed?: number
  remaining?: number
  completedPerSecond?: number
  peakBacklog?: number
  startP99?: number | null
  drainMs?: number | null
  expected?: number
  started?: number
  ok?: boolean
  missing?: string[]
  duplicates?: string[]
  unexpected?: string[]
}
export interface Run extends Metrics {
  runId: string
  batchId?: string
  mode: Mode
  phase: string
  sequence: number
  sampledAt: string
  startedAt: string
  finishedAt?: string
  reportId?: string
  canStop: boolean
  parameters?: { count: number, rounds?: number, seconds?: number, timeout?: number, intervals?: number[], cronExpression?: string }
  rounds?: Metrics[]
  error?: string
}
export const phases: Record<string, string> = {
  STARTING: '启动中', WARMUP: '预热中', RUNNING: '运行中', STOPPING: '正在停止',
  DRAINING: '等待执行结束', COMPLETED: '已完成', STOPPED: '已停止，结果不完整', FAILED: '运行失败'
}
export function finished(run?: Run) {
  return !!run && ['COMPLETED', 'STOPPED', 'FAILED'].includes(run.phase)
}
export function workload(m: Metrics) {
  const shape = m.shape === 'burst' ? '同秒突发' : m.shape === 'uniform' ? '均匀到期' : m.shape
  return [m.interval && m.interval + ' ms', shape, m.nodes && m.nodes + ' 实例', m.round && '第 ' + m.round + ' 轮'].filter(Boolean).join(' · ')
}
export function metric(n?: number | null, unit = '') {
  return n == null ? '未采集' : n.toLocaleString('zh-CN', { maximumFractionDigits: 3 }) + unit
}
