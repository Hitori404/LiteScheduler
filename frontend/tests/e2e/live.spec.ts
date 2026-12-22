import { expect, test, type APIRequestContext } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { parse, isLosslessNumber } from 'lossless-json'

const admin = 'http://127.0.0.1:8090'
const a = 'http://127.0.0.1:8081'
const b = 'http://127.0.0.1:8082'
const cron = '0 * * * * *'

function decode(raw: string) {
  return parse(raw, (key, value) => isLosslessNumber(value)
    ? key.endsWith('Id') ? value.toString() : Number(value)
    : value)
}

async function read(request: APIRequestContext, url: string) {
  const response = await request.get(url, { timeout: 6000, maxRedirects: 0 })
  await expect(response).toBeOK()
  return decode(await response.text())
}

test('AC05 从 Cron 新建计划，跨实例追踪首次执行、尝试和消息', async ({ page, request, baseURL }) => {
  test.skip(process.env.LITESCHEDULER_LIVE !== 'litescheduler-it', '仅在专用测试项目上显式启用')
  test.setTimeout(150_000)
  expect(baseURL).toBe(admin)
  expect(await read(request, admin + '/api/admin/ready')).toMatchObject({ ready: true, testProject: true })
  const nodeA = await read(request, a + '/ready') as { nodeId: string }
  const nodeB = await read(request, b + '/ready') as { nodeId: string }
  expect(nodeA.nodeId).toBeTruthy()
  expect(nodeB.nodeId).toBeTruthy()
  expect(nodeB.nodeId).not.toBe(nodeA.nodeId)

  const jobName = 'AC05-' + randomUUID()
  await page.goto('/#/cron')
  await page.getByLabel('Cron 表达式', { exact: true }).fill(cron)
  await page.getByRole('button', { name: '带入新建任务' }).click()
  await page.getByLabel('新任务名称').fill(jobName)
  await expect(page.getByLabel('Cron 表达式', { exact: true })).toHaveValue(cron)
  const saved = page.waitForResponse(r => r.url() === admin + '/api/scheduler/jobs' && r.request().method() === 'POST')
  await page.getByRole('button', { name: '保存', exact: true }).click()
  const response = await saved
  expect(response.status()).toBe(201)
  const plan = decode(await response.text()) as { jobId: string, nextFireTime: string }
  expect(plan.jobId).toMatch(/^[1-9]\d*$/)
  const path = '/jobs/' + plan.jobId
  try {
    expect(plan).toMatchObject({ jobName, cronExpression: cron, version: 0, enabled: true })
    expect(await read(request, a + path)).toMatchObject({ jobName, jobId: plan.jobId })
    await expect(page.getByText(/已保存 #.*版本 0/)).toBeVisible()
    await expect.poll(() => read(request, b + path + '/executions'), {
      timeout: 95_000, intervals: [1000],
    }).toEqual([expect.objectContaining({ scheduledTime: plan.nextFireTime, status: 'SUCCESS' })])
    const [execution] = await read(request, b + path + '/executions') as { executionId: string }[]
    const id = execution.executionId
    expect(await read(request, b + '/executions/' + id)).toMatchObject({
      jobId: plan.jobId, executionId: id, scheduledTime: plan.nextFireTime, status: 'SUCCESS',
      attempts: [{ attemptNo: 1, result: 'SUCCESS' }],
    })

    await page.getByRole('button', { name: '查看执行记录' }).click()
    const row = page.getByRole('row').filter({ hasText: jobName })
    await expect(row).toContainText('成功')
    await expect(row.getByRole('cell', { name: id, exact: true })).toBeVisible()
    await row.getByRole('link', { name: '详情' }).click()
    const drawer = page.getByRole('dialog')
    await expect(drawer).toContainText('已领取 1 次')
    await drawer.getByRole('link', { name: '查看第 1 次消息' }).click()
    await expect(page).toHaveURL(new RegExp('/messages\\?executionId=' + id + '&attemptNo=1(?:&|$)'))
    const message = page.getByRole('row').filter({ hasText: '返回执行详情' })
    await expect(message).toHaveCount(1)
    await expect(message.getByRole('cell')).toContainText([id, '第 1 次', '已确认发布'])
    await message.getByRole('link', { name: '返回执行详情' }).click()
    await expect(drawer).toContainText('执行 #' + id)
  } finally {
    const current = await read(request, a + path) as { version: number }
    expect(current).toMatchObject({ jobName })
    const paused = await request.post(a + path + '/pause', { data: { version: current.version }, timeout: 6000 })
    await expect(paused).toBeOK()
    expect(await paused.json()).toMatchObject({ enabled: false })
  }
})
