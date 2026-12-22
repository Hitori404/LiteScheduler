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
  cancelled?: number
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
  extra?: string[]
  unexpected?: string[]
  missingCount?: number
  unfinished?: string[]
  scheduleP99?: number
  confirmP99?: number
}
export interface ClusterSample {
  sampledAt: string
  nodes: number
  shardsByNode: Record<string, number>
  backlog: number
  completedPerSecond: number
}
export interface Run extends Metrics {
  clusterSamples?: ClusterSample[]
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
  environment?: Record<string, string>
  aggregation?: string
  cleaned?: boolean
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
export interface Report extends Run {
  reportId: string
  cleanupAllowed?: boolean
  cleanupReason?: string
  stopped?: boolean
  counts?: { jobs: number, executions: number, attempts: number, messages: number }
}
export function target(run: Run) {
  return run.mode === 'isolated' ? '隔离环境' : run.mode === 'cluster' ? '当前集群' : '未知环境'
}
export function outcome(run: Run) {
  if (run.phase === 'STOPPED') return phases.STOPPED
  if (run.phase === 'FAILED' || run.ok === false) return '对账失败'
  return run.phase === 'COMPLETED' && run.ok ? '对账通过' : '结果未知'
}
export function drain(m: Metrics) {
  if (m.failed || m.cancelled || m.remaining || m.missing?.length || m.unfinished?.length ||
      m.completed != null && m.completed < (m.expected ?? m.due ?? 0)) return '未排空'
  return metric(m.drainMs, ' ms')
}
export function anomalies(m: Metrics) {
  const labels = { missing: '缺失执行', duplicates: '重复执行', extra: '额外执行', unexpected: '计划外执行',
    missingMessages: '缺失消息', notStarted: '未启动', unfinished: '未成功完成', badVersion: '版本异常',
    badEvents: '事件异常', duplicateLogs: '重复日志' }
  return Object.entries(m).flatMap(([key, ids]) => {
    if (!(key in labels) || !Array.isArray(ids) || !ids.length) return []
    return [labels[key as keyof typeof labels] + '（' + ids.length + '）' + ids.join('、')]
  }).join(' · ')
}
