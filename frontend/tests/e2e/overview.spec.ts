import { test, expect, type Page } from '@playwright/test'

test.use({ timezoneId: 'America/Los_Angeles' })
const from = '2026-12-20T16:00:00Z'
const to = '2026-12-21T16:00:00Z'
const sampledAt = '2026-12-21T07:05:30Z'
const counts = { WAITING: 3, SUCCESS: 8, FAILED: 2, CANCELLED: 0, RUNNING: 0, RETRY_WAIT: 0 }
const overview = {
  from, to, sampledAt, jobCount: 6, retryWaiting: 4, statusCounts: counts,
  buckets: [{ from, to: '2026-12-20T17:00:00Z', statusCounts: counts }], recentExecutions: []
}

test.beforeEach(async ({ page }) => {
  await page.route(url => url.pathname.startsWith('/api/'), route => route.fulfill({ status: 503, body: '' }))
})

test('今日状态分布按原定时间下钻，成功率只统计已完成的结果', async ({ page }) => {
  await page.route('**/api/overview*', route => route.fulfill({ json: overview }))
  await page.goto('/#/dashboard')
  const main = page.getByRole('main')
  await expect(main.getByRole('link', { name: /今日执行数/ })).toContainText('13')
  await expect(main.getByRole('link', { name: /执行成功率/ })).toContainText('80%')
  await expect(main).toContainText('2026-12-21 15:05:30')
  await main.getByRole('link', { name: /最终失败.*2/ }).click()
  await expect(page).toHaveURL(/#\/executions\?/)
  const query = new URLSearchParams(page.url().split('?')[1])
  expect(Object.fromEntries(query)).toMatchObject({ status: 'FAILED', includeBenchmarks: 'false', from, to })
})

test('时间桶与压测筛选一致，等待重试为当前存量', async ({ page }) => {
  await page.route('**/api/overview*', route => route.fulfill({ json: overview }))
  await page.goto('/#/dashboard?includeBenchmarks=true')
  const main = page.getByRole('main')
  await main.getByText('分时明细').click()
  await main.getByRole('link', { name:/00:00.*01:00/ }).click()
  await expect(page).toHaveURL(/#\/executions\?/)
  const query = new URLSearchParams(page.url().split('?')[1])
  expect(Object.fromEntries(query)).toMatchObject({ includeBenchmarks:'true', from, to:overview.buckets[0].to })
  await page.goto('/#/monitor/scheduling')
  await main.getByRole('link', { name:/等待重试.*4/ }).click()
  await expect(page).toHaveURL(/status=RETRY_WAIT/)
  expect(page.url()).not.toContain('from=')
})

function cluster() {
  const instances = ['app-a','app-b','app-c','app-d','app-e'].map((name, i) => ({
    name, port:8081+i, nodeId:i < 2 ? 'node-' + i : null,
    reachable:i<2, ready:i<2 ? true : null, containerState:i<2 ? 'running' : 'absent',
    allowedActions:i<2 ? ['stop','restart'] : ['start'], operation:null, operationError:null
  }))
  return {
    sampledAt, writable:true, databaseAvailable:true, dockerAvailable:true, instances,
    nodes:instances.slice(0,2).map(({ nodeId }) => ({ nodeId, alive:true, capacity:16, heartbeatAt:sampledAt })),
    leader:{ ownerId:'node-0', term:'7', leaseUntil:to, valid:true },
    shards:Array.from({ length:16 }, (_,shardId) => ({
      shardId, epoch:'12', leaseUntil:to, valid:true, ownerId:'node-' + shardId % 2, handingOver:shardId === 1
    })),
    executors:[{ instance:null, executorId:'previous', consumerState:null, lastClaimedAt:sampledAt, running:0 }]
  }
}

test('今日无结果时可查看最近执行，分片交接不重复计入有效持有', async ({ page }) => {
  await page.route('**/api/cluster', route => route.fulfill({ json:cluster() }))
  await page.route('**/api/overview*', route => route.fulfill({ json:{
    ...overview, statusCounts:{ ...counts, SUCCESS:0, FAILED:0 },
    recentExecutions:[{ executionId:'42', jobId:'1', jobName:'备份', status:'WAITING', scheduledTime:from, currentAttempt:1 }]
  } }))
  await page.goto('/#/dashboard')
  const main = page.getByRole('main')
  await expect(main).toContainText('暂无已完成结果')
  await expect(main.getByRole('link', { name:/在线调度节点/ })).toContainText('2')
  await expect(main.getByRole('link',{ name:/备份/ })).toHaveAttribute('href', /executionId=42/)
  await main.getByRole('link', { name:'集群概览' }).click()
  await expect(main).toContainText('有效持有 15')
  await expect(main).toContainText('待交接 1')
  await main.getByRole('link', { name:'分片明细' }).click()
  await main.getByRole('button',{ name:'app-b' }).click()
  await expect(main.getByRole('row')).toHaveCount(9)
})
