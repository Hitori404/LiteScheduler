import { afterEach, expect, it } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import axios, { AxiosError } from 'axios'
import ElementPlus from 'element-plus'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import Executions from '@/views/records/Executions.vue'
import Messages from '@/views/records/Messages.vue'

const original = axios.defaults.adapter
enableAutoUnmount(afterEach)
afterEach(() => {
  axios.defaults.adapter = original
  document.body.replaceChildren()
})

const execution = {
  jobId: '52', executionId: '9007199254740993', jobName: '旧名称',
  scheduledTime: '2026-12-20T16:00:00Z', currentAttempt: 1, status: 'SUCCESS', nextRetryTime: null,
}
const page = <T>(items: T[]) => ({ items, total: items.length, size: 20, page: 1 })

async function visit(path: string, respond: (url: URL, method: string, body?: string) => unknown) {
  axios.defaults.adapter = async config => {
    const url = new URL(axios.getUri(config), location.href)
    const data = url.pathname === '/api/cluster' ? { writable: true } :
      await respond(url, config.method!, config.data)
    const status = data instanceof Error ? Number(data.name) : 200
    const response = { data: JSON.stringify(data instanceof Error ? { detail: data.message } : data),
      status, statusText: '', headers: {}, config }
    if (status >= 400) throw new AxiosError('', '', config, {}, response)
    return response
  }
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/executions', component: Executions },
    { path: '/messages', component: Messages },
  ] })
  await router.push(path)
  const view = mount(RouterView, { attachTo: document.body, global: { plugins: [router, ElementPlus] } })
  await flushPromises()
  return view
}

it('按上海原定时间筛选执行快照，保留长编号并在修改范围时回到首页', async () => {
  const view = await visit('/executions?page=2&includeBenchmarks=true', ({ pathname, searchParams: q }) =>
    pathname === '/api/executions' && q.get('page') === '1' && q.get('includeBenchmarks') === 'true'
      && q.get('from') === '2026-12-20T16:00:00.000Z' && q.get('to') === '2026-12-21T16:00:00.000Z'
      ? page([execution]) : page([]))
  await view.get('input[aria-label="原定触发起始时间"]').setValue('2026-12-21T00:00')
  await view.get('input[aria-label="原定触发结束时间"]').setValue('2026-12-22T00:00')
  await view.get('form').trigger('submit')
  await flushPromises()
  expect(view.text()).toContain('9007199254740993')
  expect(view.text()).toContain('旧名称')
  expect(view.text()).toContain('2026-12-21 00:00:00')
})

async function click(label: string) {
  const button = Array.from(document.querySelectorAll<HTMLElement>('button,a')).find(e => e.textContent?.trim() === label)
  expect(button, label).toBeDefined()
  button!.click()
  await flushPromises()
}

it('单计划历史用末项编号翻页，空页可回退且不猜测总数', async () => {
  const view = await visit('/executions?jobId=52', ({ pathname, searchParams: q }) => {
    if (pathname !== '/api/scheduler/jobs/52/executions' || q.get('limit') !== '20') return page([])
    if (q.get('beforeExecutionId') === '81') return []
    return Array.from({ length: 20 }, (_, i) => ({ ...execution, executionId: String(100 - i) }))
  })
  expect(view.text()).toContain('旧名称')
  expect(view.text()).not.toContain('共 20 条')
  await click('下一页')
  expect(view.text()).toContain('无匹配记录')
  await click('上一页')
  expect(view.text()).toContain('旧名称')
})

it('深链打开执行详情，按当前尝试定位消息，发布确认与领取结果独立显示', async () => {
  const queued = { ...execution, executionId: '42', status: 'WAITING', currentAttempt: 2 }
  const view = await visit('/executions?executionId=42', ({ pathname, searchParams: q }) => {
    if (pathname === '/api/scheduler/executions/42') return { ...queued, attempts: [
      { attemptNo: 1, claimedAt: '2026-12-20T16:01:00Z', finishedAt: '2026-12-20T16:02:00Z',
        result: 'FAILED', errorMessage: '打印失败' }
    ] }
    if (pathname === '/api/messages') return page(q.get('executionId') === '42' && q.get('attemptNo') === '2'
      ? [{ messageId: '702', executionId: '42', attemptNo: 2, status: 'SENT', failureCount: 0,
          createdAt: '2026-12-20T16:02:01Z', sentAt: '2026-12-20T16:02:04Z' }] : [])
    return page([queued])
  })
  expect(document.body.textContent).toContain('已领取 1 次')
  expect(document.body.textContent).toContain('打印失败')
  expect(document.body.textContent).toContain('已有消息，暂无领取记录')
  await click('查看第 2 次消息')
  expect(view.text()).toContain('702')
  expect(view.text()).toContain('已确认发布')
  expect(view.text()).not.toContain('执行成功')
  await click('返回执行详情')
  expect(document.body.textContent).toContain('打印失败')
})
