import { get } from '@/api/http'
import { useQuery } from '@/composables/useQuery'

export type Action = 'start'|'stop'|'restart'
export interface Instance {
  name:string
  port:number
  containerState:'running'|'exited'|'absent'|'unknown'
  reachable:boolean|null
  ready:boolean|null
  nodeId:string|null
  operation:'starting'|'stopping'|'restarting'|null
  operationError:string|null
  allowedActions:Action[]
}
interface Lease { ownerId:string|null, leaseUntil:string, valid:boolean }
interface Shard extends Lease { shardId:number, epoch:string, handingOver:boolean }
export interface Cluster {
  sampledAt:string
  writable:boolean
  dockerAvailable:boolean
  databaseAvailable:boolean
  instances:Instance[]
  nodes:{ nodeId:string, heartbeatAt:string, capacity:number, alive:boolean }[]
  leader:(Lease & { term:string })|null
  shards:Shard[]
  executors:{
    instance:string|null, executorId:string, consumerState:'ACTIVE'|'INACTIVE'|null,
    lastClaimedAt:string|null, running:number|null
  }[]
}

export function useCluster(interval = 2000) {
  return useQuery(signal => get<Cluster>('/api/cluster', {}, signal), interval)
}

export const container = { running:'运行中', exited:'已停止', absent:'未启动', unknown:'未采集' }
export const operation = { starting:'启动中', stopping:'停止中', restarting:'重启中' }
export const online = (c:Cluster) => c.databaseAvailable ? c.nodes.filter(n => n.alive).length : undefined
export const heartbeat = (c:Cluster, i:Instance) => c.nodes.find(n => n.nodeId === i.nodeId)
export const owner = (c:Cluster, id?:string|null) => id && c.instances.find(i => i.nodeId === id)?.name
export const leader = (c:Cluster, i:Instance) => !!i.nodeId && c.leader?.valid && c.leader.ownerId === i.nodeId
export const held = (c:Cluster, i:Instance) => c.shards.filter(s => s.valid && s.ownerId === i.nodeId && i.nodeId)
export function state(s:Shard) {
  if (!s.ownerId) return '未分配'
  if (!s.valid) return '已过期'
  return s.handingOver ? '待交接' : '有效持有'
}
export function readiness(i:Instance) {
  if (i.operation) return operation[i.operation]
  if (i.containerState === 'absent' || i.containerState === 'exited') return container[i.containerState]
  if (i.reachable === false) return '不可达'
  return i.ready == null ? '未采集' : i.ready ? '已就绪' : '未就绪'
}
export const palette = ['#75adff','#58d9c4','#b394ff','#fa92c7','#88cf83']
export function color(c:Cluster, s:Shard) {
  if (!s.valid) return s.ownerId ? 'var(--red)' : 'var(--muted)'
  if (s.handingOver) return 'var(--yellow)'
  return palette[c.instances.findIndex(i => i.nodeId === s.ownerId)] || '#b6c2d7'
}
