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

test.beforeEach(async ({ request, baseURL }) => {
  test.skip(process.env.LITESCHEDULER_LIVE !== 'litescheduler-it', '仅在专用测试项目上显式启用')
  expect(baseURL).toBe(admin)
  expect(await read(request, admin + '/api/admin/ready')).toMatchObject({ ready: true, testProject: true })
  const nodeA = await read(request, a + '/ready') as { nodeId: string }
  const nodeB = await read(request, b + '/ready') as { nodeId: string }
  expect(nodeA.nodeId).toBeTruthy()
  expect(nodeB.nodeId).toBeTruthy()
  expect(nodeB.nodeId).not.toBe(nodeA.nodeId)
})

test('资源中心通过本机 Admin 登记单脚本，原编号重发可找回，直接访问实例被拒绝', async ({ page, request }) => {
  const fileName = '日报 + ' + randomUUID() + '.py'
  const buffer = Buffer.from("print('测试')\n")
  await page.goto('/#/dashboard')
  await page.getByRole('navigation', { name: '主导航' }).getByRole('link', { name: '资源中心' }).click()
  await page.getByRole('button', { name: '上传脚本' }).click()
  await page.getByLabel('选择 Python 脚本').setInputFiles({ name: fileName, mimeType: 'text/plain', buffer })
  const posted = page.waitForResponse(r => r.url().startsWith(admin + '/api/resources?') && r.request().method() === 'POST')
  await page.getByRole('button', { name: '确认上传' }).click()
  const response = await posted
  expect(response.status()).toBe(200)
  const saved = await response.json()
  expect(saved).toMatchObject({ fileName, entryPoint: fileName, sizeBytes: buffer.length, status: 'READY' })
  expect(saved.resourceId).toMatch(/^[1-9]\d*$/)
  await page.getByRole('button', { name: '按编号定位' }).click()
  await expect(page.getByLabel('资源编号', { exact: true })).toHaveValue(saved.resourceId)
  const row = page.getByRole('row').filter({ hasText: fileName })
  await expect(row).toContainText('可用')
  const payload = { data: buffer, headers: { 'Content-Type': 'application/octet-stream' }, maxRedirects: 0 }
  const replay = await request.post(response.url(), payload)
  expect(await replay.json()).toEqual(saved)
  expect(await read(request, admin + '/api/resources?fileName=' + encodeURIComponent(fileName)))
    .toMatchObject({ total: 1, items: [saved] })
  for (const instance of [a, b]) {
    const direct = await request.post(instance + '/resources' + new URL(response.url()).search, payload)
    expect(direct.status()).toBe(403)
  }
})

test('从可用脚本创建日报，暂停后按原参数试跑，两个实例和只读查询看到相同结果', async ({ page, request }) => {
  test.setTimeout(90_000)
  const name = '试跑-' + randomUUID()
  const file = name + '.py'
  const script = [
    'import sys, pathlib',
    'assert sys.version_info[:2] == (3, 14)',
    'assert sys.argv[1:] == ["华 东", "", "--原样"]',
    'pathlib.Path("temporary.txt").write_text("ok")',
    'print("上" * 23000 + "<b>标准输出</b>")',
    'print("下" * 23000 + "<i>标准错误</i>", file=sys.stderr)',
    'pathlib.Path("output/report.csv").write_text(",".join(sys.argv[1:]))',
  ].join('\n')
  const upload = await request.post(admin + '/api/resources', {
    params: { requestId:randomUUID(), fileName:file },
    data:Buffer.from(script), headers:{ 'Content-Type':'application/octet-stream' }
  })
  await expect(upload).toBeOK()
  const { resourceId } = await upload.json()
  await page.goto('/#/jobs')
  await page.getByRole('button', { name: '新建任务' }).click()
  await page.getByLabel('新任务名称').fill(name)
  await page.getByLabel('Cron 表达式', { exact: true }).fill('0 0 8 * * *')
  await page.getByRole('button', { name: 'Python 脚本', exact: true }).click()
  await page.getByLabel('查找可用脚本').fill(resourceId)
  await page.getByRole('button', { name: '查找', exact: true }).click()
  await page.getByRole('button', { name:file + ' #' + resourceId }).click()
  for (let i = 0; i < 3; i++) await page.getByRole('button', { name: '添加参数' }).click()
  await page.getByLabel('参数 1').fill('华 东')
  await page.getByLabel('参数 3').fill('--原样')
  const saved = page.waitForResponse(r => r.url() === admin + '/api/scheduler/jobs' && r.request().method() === 'POST')
  await page.getByRole('button', { name:'保存', exact:true }).click()
  const plan = decode(await (await saved).text()) as { jobId:string, version:number }
  expect(plan).toMatchObject({ resourceId, executionMode:'PYTHON', arguments:['华 东', '', '--原样'], maxAttempts:1 })
  const path = '/jobs/' + plan.jobId
  const paused = await request.post(admin + '/api/scheduler' + path + '/pause', { data:{version:plan.version} })
  await expect(paused).toBeOK()
  expect(await read(request, b + path + '/executions')).toEqual([])
  await page.goto('/#/resources?resourceId=' + resourceId)
  await page.getByRole('link', { name:'查看引用计划' }).click()
  const row = page.getByRole('row').filter({hasText:name})
  await expect(row).toContainText('已暂停')
  await row.getByRole('button', { name:'立即执行' }).click()
  const accepted = page.waitForResponse(r => r.url().endsWith(path + '/run-now'))
  await page.getByRole('button', { name:'确认执行' }).click()
  const { executionId } = await (await accepted).json()
  const detail = '/executions/' + executionId
  await expect.poll(() => read(request, a + detail), {timeout:35_000, intervals:[500]}).toMatchObject({
    status:'SUCCESS', triggerType:'MANUAL', scheduledTime:null, resourceId, attempts:[{exitCode:0}]
  })
  const actual = await read(request, b + detail) as {
    attempts:{ nodeId:string, executorId:string, durationMillis:number, attemptDurationMillis:number }[]
  }
  const attempt = actual.attempts[0]
  expect(attempt).toMatchObject({ nodeId:expect.any(String), executorId:expect.any(String), exitCode:0,
    startedAt:expect.any(String), endedAt:expect.any(String), durationMillis:expect.any(Number),
    attemptDurationMillis:expect.any(Number) })
  expect(attempt.attemptDurationMillis).toBeGreaterThanOrEqual(attempt.durationMillis)
  expect(await read(request, admin + '/api' + detail)).toMatchObject(actual)
  const drawer = page.getByRole('dialog')
  await expect(drawer).toContainText('手动受理时间')
  await expect(drawer).toContainText(attempt.nodeId, { timeout:10_000 })
  await expect(drawer).toContainText(attempt.executorId)
  await expect(drawer.getByText('尝试总耗时', { exact:true }).locator('+ dd')).toHaveText(attempt.attemptDurationMillis + ' 毫秒')
  await expect(drawer.getByText('运行耗时', { exact:true }).locator('+ dd')).toHaveText(attempt.durationMillis + ' 毫秒')
  await expect(drawer.getByText('退出码', { exact:true }).locator('+ dd')).toHaveText('0')
  const csv = drawer.getByRole('link', {name:'下载 report.csv'})
  await expect(csv).toBeVisible({timeout:30_000})
  await expect(drawer.locator('pre')).toHaveCount(2)
  await expect(drawer.locator('pre b, pre i')).toHaveCount(0)
  await expect(drawer.getByText('预览已截断', {exact:false})).toHaveCount(2)
  const url = await csv.getAttribute('href')
  const download = page.waitForEvent('download')
  await csv.click()
  const savedFile = await download
  expect(savedFile.suggestedFilename()).toBe('report.csv')
  expect(await (await import('node:fs/promises')).readFile(await savedFile.path(), 'utf8')).toBe('华 东,,--原样')
  const viaCore = await read(request, admin + '/api/scheduler' + detail) as {outputs:unknown[]}
  expect(await read(request, admin + '/api' + detail)).toMatchObject({outputs:viaCore.outputs})
  expect(actual).not.toHaveProperty('outputs')
  expect((await request.get(b + url!.slice(4))).status()).toBe(403)
  expect((await request.get(admin + url!.replace('/attempts/1/', '/attempts/2/'))).status()).toBe(404)
  expect((await request.get(admin + url + '?objectKey=test')).status()).toBe(400)
  for (const [file, content] of [['stdout', '上'.repeat(23000) + '<b>标准输出</b>\n'],
                                 ['stderr', '下'.repeat(23000) + '<i>标准错误</i>\n']]) {
    const href = await drawer.getByRole('link', {name:'下载 ' + file + '.log'}).getAttribute('href')
    const log = await request.get(admin + href)
    expect((await log.body()).equals(Buffer.from(content))).toBe(true)
  }
})

test('AC05 从 Cron 新建计划，跨实例追踪首次执行、尝试和消息', async ({ page, request }) => {
  test.setTimeout(150_000)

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
