import { expect, test } from '@playwright/test'

const id = '9007199254740993'
const fileName = '每日报表 + 1.py'
const resource = {
  resourceId: id, fileName, entryPoint: fileName, sizeBytes: 8,
  status: 'READY', failureReason: null, createdAt: '2026-12-27T00:00:00Z'
}

test('上传原始脚本，断线先核对再手动重发，主动再提交使用新编号', async ({ page }) => {
  const requests: string[] = []
  const lookups: string[] = []
  const bytes = Buffer.from("print('每日')\n")
  await page.route('**/api/resources**', async route => {
    const request = route.request()
    const params = new URL(request.url()).searchParams
    const requestId = params.get('requestId')
    if (request.method() === 'GET') {
      if (requestId) lookups.push(requestId)
      return route.fulfill({ json: { items: [], total: 0, size: 20, page: 1 } })
    }
    expect(params.get('fileName')).toBe(fileName)
    expect(request.headers()['content-type']).toBe('application/octet-stream')
    expect(request.postDataBuffer()).toEqual(bytes)
    expect(requestId).toMatch(/^[a-f0-9-]{36}$/)
    requests.push(requestId!)
    if (requests.length === 1) return route.abort('connectionreset')
    return route.fulfill({ json: { ...resource, resourceId: requests.length === 2 ? id : '42' } })
  })
  await page.goto('/#/resources')
  async function submit() {
    await page.getByRole('button', { name: '上传脚本' }).click()
    await page.getByLabel('选择 Python 脚本').setInputFiles({ name: fileName, mimeType: 'text/plain', buffer: bytes })
    await page.getByRole('button', { name: '确认上传' }).click()
  }
  await submit()
  await expect(page.getByRole('button', { name: '重发原请求' })).toBeEnabled()
  expect(requests).toHaveLength(1)
  expect(lookups).toEqual(requests)
  await page.getByRole('button', { name: '重发原请求' }).click()
  await expect(page.getByText('已登记 #' + id, { exact: false })).toBeVisible()
  expect(requests[1]).toBe(requests[0])
  await submit()
  await expect(page.getByText('已登记 #42', { exact: false })).toBeVisible()
  expect(requests[2]).not.toBe(requests[0])
})

test('响应丢失后按原请求找回已保存的结果，无需再次上传', async ({ page }) => {
  let stored = ''
  let writes = 0
  await page.route('**/api/resources**', route => {
    const request = route.request()
    const requestId = new URL(request.url()).searchParams.get('requestId')
    if (request.method() === 'POST') {
      writes++
      stored = requestId!
      return route.abort('connectionreset')
    }
    const items = stored && requestId === stored ? [resource] : []
    return route.fulfill({ json: { items, total: items.length, size: 20, page: 1 } })
  })
  await page.goto('/#/resources')
  await page.getByRole('button', { name: '上传脚本' }).click()
  const picker = page.getByLabel('选择 Python 脚本')
  await picker.setInputFiles({ name: fileName, mimeType: 'text/plain', buffer: Buffer.alloc(0) })
  await expect(page.getByText('脚本不能为空')).toBeVisible()
  await expect(page.getByRole('button', { name: '确认上传' })).toBeDisabled()
  await picker.setInputFiles({ name: fileName, mimeType: 'text/plain', buffer: Buffer.from('pass') })
  await page.getByRole('button', { name: '确认上传' }).click()
  await expect(page.getByText('已登记 #' + id, { exact: false })).toBeVisible()
  expect(writes).toBe(1)
})

test('保存结果未知且回读失败时，刷新页面仍可用原请求恢复资源', async ({ page }) => {
  const ids: string[] = []
  const failed = { ...resource, status: 'FAILED', failureReason: '程序文件保存或读取失败，请检查私有存储' }
  await page.route('**/api/resources**', route => {
    const request = route.request()
    const requestId = new URL(request.url()).searchParams.get('requestId')
    if (request.method() === 'POST') {
      ids.push(requestId!)
      return route.fulfill({ json: ids.length === 1 ? failed : resource })
    }
    const items = ids.length === 1 && requestId === ids[0] ? [failed] : []
    return route.fulfill({ json: { items, total: items.length, page: 1, size: 20 } })
  })
  const file = { name: fileName, mimeType: 'text/plain', buffer: Buffer.from('pass') }
  await page.goto('/#/resources')
  await page.getByRole('button', { name: '上传脚本' }).click()
  await page.getByLabel('选择 Python 脚本').setInputFiles(file)
  await page.getByRole('button', { name: '确认上传' }).click()
  await expect(page.getByRole('dialog')).toContainText(failed.failureReason)
  await expect(page.getByRole('button', { name: '重发原请求' })).toBeEnabled()
  await page.reload()
  await page.getByRole('button', { name: '核对上次上传' }).click()
  await expect(page.getByRole('dialog')).toContainText(failed.failureReason)
  await page.getByLabel('选择 Python 脚本').setInputFiles(file)
  await page.getByRole('button', { name: '重发原请求' }).click()
  await expect(page.getByText('已登记 #' + id, { exact: false })).toBeVisible()
  expect(ids).toEqual([ids[0], ids[0]])
})

test('按文件名和长编号查询，查看准备结果和失败原因', async ({ page }) => {
  await page.route('**/api/resources**', route => {
    const params = new URL(route.request().url()).searchParams
    const items = [
      resource,
      { ...resource, resourceId: '37', status: 'FAILED', failureReason: '程序文件校验失败' },
      { ...resource, resourceId: '36', fileName: 'other.py', entryPoint: 'other.py', status: 'PREPARING' }
    ].filter(row => (!params.get('fileName') || row.fileName.includes(params.get('fileName')!))
      && (!params.get('resourceId') || row.resourceId === params.get('resourceId')))
    return route.fulfill({ json: { items, total: items.length, page: 1, size: 20 } })
  })
  await page.goto('/#/resources')
  await expect(page.getByRole('row').filter({ hasText: id })).toContainText('可用')
  await expect(page.getByText('准备中')).toBeVisible()
  await expect(page.getByText('程序文件校验失败')).toBeVisible()
  await page.getByLabel('文件名', { exact: true }).fill('报表 +')
  await page.getByRole('button', { name: '查询' }).click()
  await expect(page.getByRole('row')).toHaveCount(3)
  await page.getByLabel('资源编号', { exact: true }).fill(id)
  await page.getByRole('button', { name: '查询' }).click()
  await expect(page.getByRole('row')).toHaveCount(2)
  await expect(page.getByRole('row').last()).toContainText(id)
  await page.reload()
  await expect(page.getByRole('row').last()).toContainText(id)
  await expect(page.getByLabel('资源编号', { exact: true })).toHaveValue(id)
  await page.getByRole('button', { name: '重置' }).click()
  await expect(page.getByRole('row')).toHaveCount(4)
})
