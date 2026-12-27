import { afterEach, expect, it } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import { h, nextTick } from 'vue'
import axios, { AxiosError, type InternalAxiosRequestConfig } from 'axios'
import ElementPlus from 'element-plus'
import Jobs from '@/views/jobs/Jobs.vue'
import Cron from '@/views/jobs/Cron.vue'

const adapter = axios.defaults.adapter
const endpoint = '/api/scheduler/jobs'
const job = { jobId: '9007199254740993', jobName: '每日报表', enabled: true, nextFireTime: '2026-02-05T00:00:00Z', version: 0, cronExpression: '0 0 8 * * *' }
let app: VueWrapper
afterEach(() => {
  axios.defaults.adapter = adapter
  app?.unmount()
  document.body.replaceChildren()
})

async function visit(handler: (request: InternalAxiosRequestConfig) => [number, unknown], path = '/jobs') {
  axios.defaults.adapter = async config => {
    const [status, data] = handler(config)
    const response = { config, data: JSON.stringify(data), status, statusText: '', headers: {} }
    if (status >= 400) throw new AxiosError('HTTP ' + status, 'ERR_BAD_REQUEST', config, null, response)
    return response
  }
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/jobs', component: Jobs }, { path: '/cron', component: Cron },
    { path: '/executions', component: { template: '<div>执行记录</div>' } },
    { path: '/cluster/schedulers', component: { template: '<div>节点</div>' } },
  ] })
  await router.push(path)
  app = mount({ render: () => h(RouterView) }, { attachTo: document.body, global: { plugins: [router, ElementPlus] } })
  await flushPromises()
  return router
}

const visible = () => document.body.textContent
function button(name: string) {
  const match = [...document.querySelectorAll('button')].find(b => b.textContent?.trim() === name)
  if (!match) throw new Error('找不到按钮 ' + name + '，当前页面 ' + visible())
  return match
}
async function click(name: string) {
  button(name).click()
  await flushPromises()
  await nextTick()
}
async function input(name: string, value: string) {
  const el = document.querySelector<HTMLInputElement>('input[aria-label="' + name + '"]')!
  el.value = value
  el.dispatchEvent(new Event('input', { bubbles: true }))
  await nextTick()
}

it('按名称检索全库并回到第一页，长编号完整传给执行记录', async () => {
  const router = await visit(({url, params}) => {
    if (url === '/api/cluster/writable') return [200, { writable: true }]
    if (url === '/api/jobs' && !params.includeBenchmarks) {
      const found = params.page === 2 || params.page === 1 && params.keyword === '报表'
      return [200, { items: found ? [job] : [{ ...job, jobId: '1', jobName: '定时通知' }], total: params.keyword ? 1 : 21, page: params.page, size: 20 }]
    }
    return [404, {}]
  })
  expect(visible()).toContain('定时通知')
  await click('下一页')
  expect(visible()).toContain('每日报表')
  await input('任务名称', '报表')
  await click('查询')
  expect(visible()).toContain('每日报表')
  expect(visible()).toContain('共 1 项')
  await click('查看历史')
  expect(router.currentRoute.value.query.jobId).toBe(job.jobId)
  router.back()
  await flushPromises()
  expect(visible()).toContain('共 1 项')
  router.back()
  await flushPromises()
  expect(visible()).toContain('第 2 页')
  router.back()
  await flushPromises()
  expect(visible()).toContain('定时通知')
})

it('仅探测可写状态，探测失败后保留草稿并禁止提交，恢复后可继续编辑', async () => {
  const requests: string[] = []
  let available = true
  await visit(({ url }) => {
    requests.push(url!)
    if (url === '/api/cluster/writable') return available ? [200, { writable: true }] : [503, {}]
    if (url === '/api/jobs') return [200, { items: [job], total: 1 }]
    return [404, {}]
  })
  expect(button('编辑').disabled).toBe(false)
  available = false
  await click('刷新')
  expect(button('编辑').disabled).toBe(true)
  expect(button('暂停').disabled).toBe(true)
  await click('新建任务')
  await input('新任务名称', '保留的草稿')
  expect(button('保存').disabled).toBe(true)
  available = true
  await click('刷新')
  expect(button('保存').disabled).toBe(false)
  expect(document.querySelector<HTMLInputElement>('input[aria-label="新任务名称"]')?.value).toBe('保留的草稿')
  expect(requests).not.toContain('/api/cluster')
})

it('新建只提交校验和修剪后的名称、规则，服务端无触发点时允许修改后提交', async () => {
  const submitted: unknown[] = []
  await visit(({method, url, data}) => {
    if (url === '/api/cluster/writable') return [200, { writable: true }]
    if (url === '/api/jobs') return [200, {items: [], total: 0}]
    if (method === 'post' && url === endpoint) {
      submitted.push(JSON.parse(data))
      return submitted.length === 1 ? [400, {detail:'Cron 格式错误或没有未来触发点'}] : [201, job]
    }
    return [404, {}]
  })
  await click('新建任务')
  await input('新任务名称', '🕑'.repeat(129))
  await click('保存')
  expect(visible()).toContain('128 个字符')
  await input('新任务名称', ' 每日报表  ')
  await input('Cron 表达式', '0 0 0 31 2 *')
  await click('保存')
  expect(visible()).toContain('没有未来触发点')
  await input('Cron 表达式', ' 0 0 8 * * * ')
  await click('保存')
  expect(submitted).toEqual([
    { jobName: '每日报表', cronExpression: '0 0 0 31 2 *' },
    { jobName: '每日报表', cronExpression: '0 0 8 * * *' },
  ])
  expect(visible()).toContain('查看执行记录')
  expect(visible()).toContain('2026-02-05 08:00:00')
  expect(visible()).toContain('版本 0')
})

it('带入新 Cron 后保留名称，版本冲突显示最新值，人工核对后才提交新版本', async () => {
  const changes: object[] = []
  await visit(({url, method, data}) => {
    if (url === '/api/cluster/writable') return [200, {writable:true}]
    if (url === '/api/jobs') return [200, {items:[job],total:1}]
    if (url === endpoint + '/' + job.jobId) {
      if (method === 'get') return [200, {...job, jobName: changes.length ? '远端新名称' : '初始名称', version: changes.length ? 4 : 2}]
      changes.push(JSON.parse(data))
      return changes.length === 1 ? [409, { detail:'计划版本冲突' }] : [200, {...job, version:5}]
    }
    return [404, {}]
  })
  await click('编辑')
  await input('新任务名称', '我的草稿')
  await click('配置 Cron')
  await input('Cron 表达式', '0 * * * * *')
  await click('应用')
  await click('保存')
  expect(visible()).toContain('远端新名称')
  expect(button('保存').disabled).toBe(true)
  const payload = {jobName:'我的草稿', cronExpression:'0 * * * * *'}
  expect(changes).toEqual([{...payload, version:2}])
  await click('已核对，使用最新版本')
  await click('保存')
  expect(changes).toEqual([{...payload, version:2},{...payload, version:4}])
})

it('暂停只在确认后发送计划版本，恢复采用服务端返回的下一次触发时间', async () => {
  const writes: string[] = []
  let row = job
  await visit(({url, method, data}) => {
    if (url === '/api/cluster/writable') return [200, {writable:true}]
    if (url === '/api/jobs') return [200, {items:[row],total:1}]
    if (method === 'post' && url === endpoint + '/' + job.jobId + (row.enabled ? '/pause' : '/resume')) {
      writes.push(data)
      row = {...row, enabled: !row.enabled, version: row.version + 1,
        nextFireTime: row.enabled ? row.nextFireTime : '2026-02-07T00:00:00Z'}
      return [200, row]
    }
    return [404, {}]
  })
  await click('暂停')
  expect(visible()).toContain('仅停止后续触发，已生成的执行仍可继续')
  expect(writes).toEqual([])
  await click('确认暂停')
  expect(visible()).toContain('暂停前计划时间')
  await click('恢复')
  await click('确认恢复')
  expect(writes).toEqual(['{"version":0}', '{"version":1}'])
  expect(visible()).toContain('2026-02-07 08:00:00')
})

it('管理查询尚未提供时，按调度接口的末项编号翻页，并提示压测范围未知', async () => {
  await visit(({url, params}) => {
    if (url !== endpoint) return [404, {}]
    if (params.afterJobId === '20') return [200, [job]]
    return [200, Array.from({length:20}, (_,i) => ({...job, jobId:String(i+1), jobName:'普通任务'}))]
  })
  expect(visible()).toContain('数据范围未知')
  await click('下一页')
  expect(visible()).toContain('每日报表')
  await click('上一页')
  expect(visible()).toContain('普通任务')
})

it('断线后继续显示创建内容并禁止直接重放创建请求', async () => {
  await visit(({url}) => {
    if (url === '/api/jobs') return [200, {items:[],total:0}]
    if (url === '/api/cluster/writable') return [200, {writable:true}]
    return [504, {}]
  }, '/jobs?cron=0+*+*+*+*+*')
  await input('新任务名称', '定时通知')
  await click('保存')
  expect(visible()).toContain('结果待核对，请先刷新确认')
  expect(button('保存').disabled).toBe(true)
  expect(document.querySelector<HTMLInputElement>('input[aria-label="新任务名称"]')?.value).toBe('定时通知')
})
