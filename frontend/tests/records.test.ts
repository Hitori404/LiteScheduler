import { afterEach, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import axios, { AxiosError } from 'axios'
import ElementPlus from 'element-plus'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import AttemptFiles from '@/views/records/AttemptFiles.vue'
import Executions from '@/views/records/Executions.vue'
import Messages from '@/views/records/Messages.vue'
import Failures from '@/views/records/Failures.vue'

const original = axios.defaults.adapter
enableAutoUnmount(afterEach)
afterEach(() => {
  vi.useRealTimers()
  axios.defaults.adapter = original
  document.body.replaceChildren()
})

const execution = {
  jobId: '52', executionId: '9007199254740993', jobName: '旧名称',
  scheduledTime: '2026-12-20T16:00:00Z', currentAttempt: 1, status: 'SUCCESS', nextRetryTime: null,
}
const page = <T>(items: T[]) => ({ items, total: items.length, size: 20, page: 1 })

async function visit(path: string, respond: (url: URL, method: string, body?: string) => unknown, writable = true) {
  axios.defaults.adapter = async config => {
    const url = new URL(axios.getUri(config), location.href)
    const data = url.pathname === '/api/cluster/writable' ? { writable } :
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
    { path: '/failures', component: Failures },
  ] })
  await router.push(path)
  const view = mount(RouterView, { attachTo: document.body, global: { plugins: [router, ElementPlus] } })
  await flushPromises()
  return view
}

it('只读详情区分手动受理、尝试领取和进程起止，显示真实零退出码', async () => {
  const manual = { ...execution, scheduledTime:null, triggerType:'MANUAL', triggeredAt:'2026-12-20T16:01:00.000012Z',
    executionMode:'PYTHON', resourceId:'9007199254740997', arguments:['上 月', ''], maxAttempts:2, timeoutSeconds:99 }
  await visit('/executions?executionId=' + manual.executionId, url => {
    if (url.pathname.endsWith('/' + manual.executionId)) return { ...manual, attempts:[{
      attemptNo:1, claimedAt:manual.triggeredAt, result:'SUCCESS', nodeId:'node-b', executorId:'runner-3',
      startedAt:'2026-12-20T16:01:02.124004Z', endedAt:'2026-12-20T16:01:03.008004Z',
      finishedAt:'2026-12-20T16:01:03.111012Z', durationMillis:884, attemptDurationMillis:3111, exitCode:0,
    }] }
    return page([manual])
  }, false)
  const detail = document.querySelector('.detail')?.textContent
  for (const field of ['手动受理时间', '2026-12-21 00:01:00', '9007199254740997', '上 月', '99 秒', '最多 2 次',
    'node-b', 'runner-3', '00:01:02.124004', '00:01:03.008004', '884 毫秒', '3111 毫秒', '退出码0']) {
    expect(detail).toContain(field)
  }
})

it('历史结果分列纯文本预览和文件，离线、待传与过期时不提供下载', async () => {
  const output = { attemptNo:1, collecting:false, files:[
    { kind:'STDOUT', fileName:'stdout.log', fileId:'abc', preview:'<i>中文</i>', truncated:true, status:'EXPIRED' },
    { kind:'STDERR', fileName:'stderr.log', fileId:'def', preview:'错误详情', status:'PENDING' },
    { kind:'ARTIFACT', fileName:'report.csv', fileId:'ghi', incomplete:true, status:'READY' },
  ] }
  await visit('/executions?executionId=' + execution.executionId, ({pathname}) =>
    pathname.endsWith('/' + execution.executionId) ? { ...execution, resourceId:'7', outputs:[output],
      attempts:[{attemptNo:1,result:'FAILED',claimedAt:execution.scheduledTime}] } : page([execution]), false)
  const detail = document.querySelector('.detail')!
  for (const label of ['标准输出', '标准错误', '<i>中文</i>', '错误详情', '截断', '已过期', '待上传', '不完整', 'report.csv']) {
    expect(detail.textContent).toContain(label)
  }
  expect(detail.querySelector('pre i')).toBeNull()
  expect(detail.querySelector('a[download]')).toBeNull()
})

it('只有当前尝试未到期的文件可下载，保留长编号并在截止时隐藏下载链接', async () => {
  vi.useFakeTimers()
  try {
    const file = { kind:'ARTIFACT' as const, fileName:'report.csv', fileId:'f', sizeBytes:17,
      incomplete:false, preview:null, truncated:false, expiresAt:new Date(Date.now()+5000).toISOString() }
    const output = { attemptNo:2, collecting:false, reason:null, files:[{ ...file, status:'PENDING' as const }] }
    const view = mount(AttemptFiles, { props:{ execution:execution.executionId, offline:false, output } })
    expect(view.find('a').exists()).toBe(false)
    await view.setProps({output:{...output, files:[{...file, status:'READY'}]}})
    expect(view.get('a').attributes('href')).toBe('/api/executions/9007199254740993/attempts/2/files/f')
    await vi.advanceTimersByTimeAsync(5000)
    expect(view.find('a').exists()).toBe(false)
    expect(view.text()).toContain('已过期')
    await view.setProps({output:{...output, files:[]}})
    expect(view.text()).toContain('无运行产物')
  } finally {
    vi.useRealTimers()
  }
})

it('按上海原定时间筛选执行快照，保留长编号并在修改范围时回到首页', async () => {
  const view = await visit('/executions?page=2&includeBenchmarks=true', ({ pathname, searchParams: q }) =>
    pathname === '/api/executions' && q.get('page') === '1' && q.get('includeBenchmarks') === 'true'
      && q.get('from') === '2026-12-20T16:00:00.000Z' && q.get('to') === '2026-12-21T16:00:00.000Z'
      ? page([execution]) : page([]))
  await view.get('input[aria-label="触发起始时间"]').setValue('2026-12-21T00:00')
  await view.get('input[aria-label="触发结束时间"]').setValue('2026-12-22T00:00')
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

it('仅按计划编号查询仍默认排除压测执行', async () => {
  const view = await visit('/executions?jobId=52', ({ pathname, searchParams: q }) =>
    pathname === '/api/executions' && q.get('jobId') === '52' && q.get('includeBenchmarks') === 'false'
      ? page([]) : [execution])
  expect(view.text()).toContain('无匹配记录')
  expect(view.text()).not.toContain('旧名称')
})

it('包含压测的单计划历史用末项编号翻页，空页可回退且不猜测总数', async () => {
  const view = await visit('/executions?jobId=52&includeBenchmarks=true', ({ pathname, searchParams: q }) => {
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

const jobHistory = '/executions?jobId=52&includeBenchmarks=true'
const schedulerHistory = '/api/scheduler/jobs/52/executions'
const adminHistory = '/api/jobs/52/executions'

it('新增执行后第二页遇到 503，回退、恢复轮询和往返翻页都沿用原游标', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
  const requests: string[] = []
  let available = true
  const rows = Array.from({ length: 100 }, (_, i) => ({ ...execution, executionId: String(100 - i) }))
  const view = await visit(jobHistory, ({ pathname, searchParams: q }) => {
    requests.push(pathname)
    if (pathname === schedulerHistory && !available) return Object.assign(new Error('未就绪'), { name: '503' })
    if (pathname === '/api/executions') {
      const offset = (Number(q.get('page')) - 1) * 20
      return { items: rows.slice(offset, offset + 20), total: rows.length }
    }
    const before = Number(q.get('beforeExecutionId') || Infinity)
    return rows.filter(row => Number(row.executionId) < before).slice(0, Number(q.get('limit')))
  })
  const ids = () => view.findAll('td.record-id').map(cell => cell.text())
  expect(ids().at(-1)).toBe('81')
  rows.unshift({ ...execution, executionId: '101' })
  available = false
  await click('下一页')
  const secondPage = Array.from({ length: 20 }, (_, i) => String(80 - i))
  expect(ids()).toEqual(secondPage)
  expect(requests).toEqual([schedulerHistory, schedulerHistory, adminHistory])
  available = true
  await vi.advanceTimersByTimeAsync(3000)
  expect(requests.at(-1)).toBe(schedulerHistory)
  expect(ids()).toEqual(secondPage)
  await click('下一页')
  expect(ids()[0]).toBe('60')
  available = false
  await click('上一页')
  expect(requests.at(-1)).toBe(adminHistory)
  expect(ids()).toEqual(secondPage)
  await click('上一页')
  expect(ids()[0]).toBe('101')
})

it('离线时管理服务从首页开始按游标翻页，保留长编号且不查询总数', async () => {
  const requests: string[] = []
  const view = await visit(jobHistory, ({ pathname, searchParams: q }) => {
    requests.push(pathname)
    if (pathname === schedulerHistory) return Object.assign(new Error('未就绪'), { name: '503' })
    if (pathname !== adminHistory || q.get('limit') !== '20') return page([])
    if (q.has('beforeExecutionId')) return q.get('beforeExecutionId') === execution.executionId ? [] : [execution]
    return Array.from({ length: 20 }, (_, i) => ({
      ...execution, executionId: String(BigInt(execution.executionId) + BigInt(19 - i))
    }))
  }, false)
  expect(view.text()).toContain(execution.executionId)
  expect(view.text()).not.toContain('共 20 条')
  requests.length = 0
  await click('下一页')
  expect(requests).toEqual([adminHistory])
  expect(view.text()).toContain('无匹配记录')
})

it.each(['400', '404'])('单计划历史出现 %s 时保留错误且不切换查询来源', async status => {
  const requests: string[] = []
  const view = await visit(jobHistory, ({ pathname }) => {
    requests.push(pathname)
    return Object.assign(new Error('查询失败 ' + status), { name: status })
  })
  expect(view.get('[role="alert"]').text()).toContain('查询失败 ' + status)
  expect(requests).toEqual([schedulerHistory])
})

it('增加时间筛选后改走通用查询，已中止的单计划请求收到 503 不再回退', async () => {
  let finish!: () => void
  const view = await visit(jobHistory, ({ pathname, searchParams: q }) => {
    if (pathname === schedulerHistory) return new Promise(resolve => {
      finish = () => resolve(Object.assign(new Error('未就绪'), { name: '503' }))
    })
    return pathname === '/api/executions' && q.get('jobId') === '52' && q.get('from') === '2026-12-20T16:00:00.000Z'
      ? page([execution]) : page([])
  })
  await view.get('input[aria-label="触发起始时间"]').setValue('2026-12-21T00:00')
  await view.get('form').trigger('submit')
  await flushPromises()
  expect(view.text()).toContain('共 1 条')
  const request = vi.spyOn(axios, 'request')
  try {
    finish()
    await flushPromises()
    expect(request).not.toHaveBeenCalled()
    expect(view.text()).toContain(execution.executionId)
  } finally {
    request.mockRestore()
  }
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

it('重试操作依据返回的等待状态和下次重试时间，缺少时间时仍可取消', async () => {
  const pending = { ...execution, status: 'RETRY_WAIT' }
  const view = await visit('/failures', () => page([
    pending,
    { ...pending, executionId: '53', currentAttempt: 2, nextRetryTime: '2026-12-20T16:03:00Z' },
    { ...pending, executionId: '54', currentAttempt: 2, maxAttempts: 2, nextRetryTime: '2026-12-20T16:03:00Z' },
  ]))
  const [incomplete, eligible, exhausted] = view.findAll('tbody tr')
  expect(incomplete.text()).not.toContain('立即重试')
  expect(incomplete.text()).toContain('取消重试')
  expect(eligible.text()).toContain('立即重试')
  expect(exhausted.text()).not.toContain('立即重试')
  expect(exhausted.text()).toContain('取消重试')
})

it('立即重试仅提交确认时的尝试号一次，状态冲突后重读，最终失败只读', async () => {
  let stale = false
  const writes: unknown[] = []
  const retry = { ...execution, executionId: '42', status: 'RETRY_WAIT', currentAttempt: 2,
    lastError: '业务超时', nextRetryTime: '2026-12-20T16:03:00Z' }
  const view = await visit('/failures', ({ pathname, searchParams: q }, method, body) => {
    if (method === 'post') {
      writes.push([pathname, body])
      stale = true
      return Object.assign(new Error('执行已进入下一次尝试'), { name: '409' })
    }
    if (q.get('status') === 'FAILED') return page([{ ...retry, currentAttempt: 3, status: 'FAILED', nextRetryTime: null }])
    return page(q.get('status') === 'RETRY_WAIT' && !stale ? [retry] : [])
  })
  expect(view.text()).toContain('业务超时')
  await click('立即重试')
  expect(document.body.textContent).toContain('执行 #42')
  await Promise.all([click('确认提前重试'), click('确认提前重试')])
  expect(writes).toEqual([['/api/executions/42/retry-now', '{"expectedAttempt":2}']])
  expect(document.body.textContent).toContain('执行已进入下一次尝试')
  expect(view.text()).toContain('无匹配记录')
  await click('最终失败')
  expect(view.text()).toContain('业务超时')
  expect(view.text()).not.toContain('立即重试')
  expect(view.text()).not.toContain('取消重试')
})

it('实例离线时抽屉读取管理服务的历史，说明只读原因且禁止取消', async () => {
  const queued = { ...execution, executionId: '42', status: 'WAITING' }
  await visit('/executions?executionId=42', ({ pathname }) => {
    if (pathname.startsWith('/api/scheduler/')) return Object.assign(new Error('未就绪'), { name: '503' })
    if (pathname === '/api/executions/42') return { ...queued, attempts: [] }
    return pathname === '/api/messages' ? page([]) : page([queued])
  }, false)
  const drawer = document.querySelector('[role="dialog"]')!
  expect(drawer.textContent).toContain('管理服务只读查询')
  expect(drawer.textContent).toContain('无可写调度实例')
  const cancel = Array.from(drawer.querySelectorAll('button')).find(e => e.textContent?.includes('取消本次执行'))
  expect(cancel?.disabled).toBe(true)
})
