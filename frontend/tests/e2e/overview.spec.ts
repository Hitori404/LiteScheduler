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
