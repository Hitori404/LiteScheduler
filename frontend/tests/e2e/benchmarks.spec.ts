import { test, expect } from '@playwright/test'

test('隔离实验校验窗口和间隔，断线后按编号恢复，忽略乱序事件', async ({ page }) => {
  const inputs: unknown[] = []
  const run = { runId: 'first', mode: 'isolated', phase: 'RUNNING', sequence: 1, canStop: true }
  let reconnecting = false
  await page.route('**/api/benchmarks**', route => {
    if (route.request().method() === 'GET') return route.fulfill({ json: {} })
    inputs.push(route.request().postDataJSON())
    return route.fulfill({ status: 202, json: run })
  })
  await page.route('**/api/benchmarks/first', route => route.fulfill({
    json: reconnecting ? { ...run, sequence: 4, completed: 37 } : run
  }))
  await page.route('**/api/benchmarks/first/events', route => {
    reconnecting = true
    const events = [
      { ...run, sequence: 3, completed: 30 },
      { ...run, sequence: 3, phase: 'FAILED', error: '过时的错误' },
      { ...run, sequence: 2, phase: 'FAILED', error: '过时的错误' }
    ]
    return route.fulfill({ contentType: 'text/event-stream', body: events.map(e => 'data: ' + JSON.stringify(e) + '\n\n').join('') })
  })
  await page.goto('/#/benchmarks/isolated')
  const start = page.getByRole('button', { name: '启动实验' })
  await expect(start).toBeEnabled()
  await page.getByLabel('观察超时').fill('5')
  await page.getByLabel('分发间隔').fill('100,100')
  await start.click()
  await expect(page.getByText(/至少比窗口多/)).toBeVisible()
  await expect(page.getByText(/间隔不能重复/)).toBeVisible()
  expect(inputs).toHaveLength(0)
  await page.getByLabel('观察超时').fill('60')
  await page.getByLabel('分发间隔').fill('1000,100')
  await start.click()
  await expect(page).toHaveURL(/runId=first/)
  await expect(page.getByText('37', { exact: true })).toBeVisible()
  await expect(page.getByText('过时的错误')).toHaveCount(0)
  await page.reload()
  await expect(page.getByText('37', { exact: true })).toBeVisible()
  expect(inputs).toEqual([{ mode: 'isolated', count: 40, rounds: 5, seconds: 4, intervals: [1000, 100], timeout: 60 }])
})

test('确认共享资源及暂停范围，等待批次剩余执行和独立报告', async ({ page }) => {
  const clusterSamples = [
    { sampledAt: '2026-12-21T08:00:00Z', nodes: 1, shardsByNode: { a: 16 }, backlog: 12, completedPerSecond: 1.5 },
    { sampledAt: '2026-12-21T08:00:09Z', nodes: 2, shardsByNode: { a: 8, b: 8 }, backlog: 9, completedPerSecond: 2.5 }
  ]
  const run = { runId: 'batch', batchId: 'batch', mode: 'cluster', phase: 'RUNNING', sequence: 1, canStop: true, registered: 40, clusterSamples, cancelled: 3 }
  const report = { ...run, phase: 'COMPLETED', sequence: 3, canStop: false, reportId: 'batch', ok: false, failed: 1, remaining: 0 }
  let stopped = false
  await page.route('**/api/cluster', r => r.fulfill({ json: { writable: true, instances: [], nodes: [], shards: [] } }))
  await page.route('**/api/benchmarks**', r => r.fulfill({ json: r.request().method() === 'POST' ? run : {} }))
  await page.route('**/api/benchmarks/batch', r => r.fulfill({ json: stopped ? report : run }))
  await page.route('**/api/benchmarks/batch/events', r => r.fulfill({ contentType: 'text/event-stream', body: ':ping\n\n' }))
  await page.route('**/api/benchmarks/batch/stop', r => {
    stopped = true
    return r.fulfill({ status: 202, json: { ...run, phase: 'DRAINING', remaining: 7, sequence: 2, canStop: false } })
  })
  await page.route('**/api/reports/batch', r => r.fulfill({ json: report }))
  await page.goto('/#/benchmarks/cluster')
  await page.getByRole('button', { name: '启动批次' }).click()
  await expect(page.getByRole('dialog')).toContainText('与普通任务共享资源')
  await page.getByRole('button', { name: '确认启动' }).click()
  await expect(page.getByRole('link', { name: '查看分片' })).toHaveAttribute('href', /runId=batch/)
  await expect(page.getByRole('row', { name: /16:00:00.*a × 16.*12.*1.5/ })).toBeVisible()
  await expect(page.getByRole('row', { name: /16:00:09.*b × 8.*9.*2.5/ })).toBeVisible()
  await page.getByRole('button', { name: '结束批次' }).click()
  await expect(page.getByRole('dialog')).toContainText('仅暂停')
  await page.getByRole('button', { name: '确认结束' }).click()
  await expect(page.getByText('对账失败', { exact: true })).toBeVisible()
  await expect(page.getByRole('link', { name: '打开报告' })).toHaveAttribute('href', /reportId=batch/)
  await page.route('**/api/reports?**', r => r.fulfill({ json: { items: [report], page: 1, total: 1, size: 20 } }))
  await page.getByRole('link', { name: '打开报告' }).click()
  const details = page.getByRole('dialog')
  await expect(details.getByRole('row', { name: /^实例数/ })).toContainText('1 → 2')
  await expect(details.getByRole('row', { name: /已取消/ })).toContainText('3')
  await expect(details.getByRole('row', { name: /16:00:09.*b × 8.*9.*2.5/ })).toBeVisible()
})

const isolated = {
  reportId: 'first', runId: 'first', phase: 'COMPLETED', mode: 'isolated', ok: true,
  parameters: { count: 5, seconds: 4, intervals: [100], rounds: 1 }, startP99: 128,
  rounds: [{ shape: 'burst', nodes: 2, interval: 100, round: 1, ok: true }]
}
const batch = {
  reportId: 'batch', runId: 'batch', batchId: 'batch', phase: 'COMPLETED', mode: 'cluster',
  parameters: { count: 7, cronExpression: '* * * * * *' }, stopped: true, remaining: 0,
  ok: false, startP99: null, drainMs: null, failed: 1, missing: ['17@2026-12-21T08:00:00Z'],
  counts: { jobs: 7, executions: 13, attempts: 14, messages: 14 }
}

test('跨环境对比突出条件、业务启动缺测、未排空及异常编号', async ({ page }) => {
  await page.route('**/api/reports?**', r => r.fulfill({ json: { items: [isolated, batch], page: 1, size: 20, total: 2 } }))
  await page.route('**/api/reports/first', r => r.fulfill({ json: isolated }))
  await page.route('**/api/reports/batch', r => r.fulfill({ json: batch }))
  await page.goto('/#/benchmarks/reports')
  await expect(page.getByLabel('选择 first')).toBeVisible()
  await page.getByLabel('选择 first').check()
  await page.getByLabel('选择 batch').check()
  await page.getByRole('button', { name: '对比报告' }).click()
  const drawer = page.getByRole('dialog')
  await expect(drawer).toContainText('实验条件不同')
  await expect(drawer.getByRole('row', { name: /业务启动延迟/ })).toContainText('128 ms未采集')
  await expect(drawer).toContainText('未排空')
  await expect(drawer).toContainText('17@2026-12-21T08:00:00Z')
  await expect(drawer).toContainText('同秒突发')
})

test('待确认的投递禁止清理，确认明细范围后只清理本批一次并保留报告', async ({ page }) => {
  await page.route('**/api/cluster', r => r.fulfill({ json: { writable: true, nodes: [], instances: [], shards: [] } }))
  let blocked = true
  const deleted: string[] = []
  await page.route('**/api/reports?**', r => r.fulfill({ json: { items: [batch], page: 1, size: 20, total: 1 } }))
  await page.route('**/api/reports/batch', r => r.fulfill({ json: {
    ...batch, cleanupAllowed: !blocked && !deleted.length, cleaned: !!deleted.length,
    cleanupReason: blocked ? '存在未处理投递' : null
  } }))
  await page.route('**/api/batches/*/details', r => {
    deleted.push(r.request().method() + ' ' + new URL(r.request().url()).pathname)
    return r.fulfill({ json: { batchId: 'batch', reportId: 'batch', cleaned: true } })
  })
  await page.goto('/#/benchmarks/reports?reportId=batch')
  const clean = page.getByRole('button', { name: '清理测试数据' })
  await expect(page.getByText('存在未处理投递')).toBeVisible()
  await expect(clean).toBeDisabled()
  blocked = false
  await page.getByRole('button', { name: '刷新报告' }).click()
  await clean.click()
  const confirm = page.getByRole('dialog', { name: '确认清理明细' })
  await expect(confirm).toContainText('批次 batch')
  await expect(confirm).toContainText('计划 7、执行 13、尝试 14、消息 14')
  await confirm.getByRole('button', { name: '确认清理' }).click()
  await expect(page.getByRole('dialog').getByText('明细已清理')).toBeVisible()
  await expect(clean).toHaveCount(0)
  await expect(page.getByRole('dialog', { name: '报告详情' })).toContainText('17@2026-12-21T08:00:00Z')
  expect(deleted).toEqual(['DELETE /api/batches/batch/details'])
})
