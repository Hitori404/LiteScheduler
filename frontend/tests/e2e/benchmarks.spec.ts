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
