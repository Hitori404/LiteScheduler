import { expect, test } from '@playwright/test'

test('管理接口不可用仍可浏览七组菜单与十六个入口，刷新和关闭页签保留查询', async ({ page }) => {
  await page.route(url => url.pathname.startsWith('/api/'), route => route.fulfill({ status: 503, body: '' }))
  await page.goto('/')
  await expect(page).toHaveURL(/#\/dashboard$/)
  await expect(page.getByRole('main')).toBeInViewport()
  const nav = page.getByRole('navigation', { name: '主导航' })
  const tabs = page.getByRole('navigation', { name: '已打开页面' })
  const position = page.getByRole('navigation', { name: '当前位置' })
  const groups = {
    任务管理: ['任务列表', 'Cron 表达式配置'],
    调度记录: ['执行记录', '消息分发记录', '失败与重试'],
    集群管理: ['集群概览', '调度器节点', '执行器节点', '分片分配'],
    系统监控: ['调度监控', '消息队列监控'],
    压测中心: ['在线压测', '集群压测', '压测报告']
  }
  await expect(nav.getByRole('link', { name: '数据概览' })).toHaveAttribute('aria-current', 'page')
  await expect(nav.locator('.group')).toHaveText(['数据概览', '任务管理', '资源中心', '调度记录', '集群管理', '系统监控', '压测中心'])
  await nav.getByRole('link', { name: '资源中心' }).click()
  await expect(page).toHaveURL(/#\/resources$/)
  await expect(position).toContainText('资源中心')
  await expect(page.getByRole('main').getByRole('button', { name: '上传脚本' })).toBeVisible()
  await nav.getByRole('link', { name: '数据概览' }).click()
  await expect(page).toHaveURL(/#\/dashboard$/)
  for (const [group, entries] of Object.entries(groups)) {
    const section = nav.getByRole('button', { name: group })
    if (await section.getAttribute('aria-expanded') !== 'true') await section.click()
    for (const name of entries) {
      const link = nav.getByRole('link', { name, exact: true })
      await link.click()
      await expect(position).toContainText(name)
      await expect(link).toHaveAttribute('aria-current', 'page')
      await expect(tabs.getByRole('link', { name, exact: true })).toHaveAttribute('aria-current', 'page')
    }
  }
  await expect(tabs.getByRole('link')).toHaveCount(16)
  await page.goto('/#/executions?jobId=42')
  await page.reload()
  await expect(position).toContainText('执行记录')
  await nav.getByRole('link', { name: '消息分发记录' }).click()
  await tabs.getByRole('button', { name: '关闭消息分发记录' }).click()
  await expect(page).toHaveURL(/#\/executions\?jobId=42/)
  await page.setViewportSize({ width: 390, height: 800 })
  await page.getByRole('button', { name: '展开导航' }).click()
  await nav.getByRole('link', { name: '数据概览' }).click()
  await expect(position).toContainText('数据概览')
  await page.goto('/#/unknown')
  await page.getByRole('link', { name: '返回概览' }).click()
  await expect(page).toHaveURL(/#\/dashboard$/)
})
