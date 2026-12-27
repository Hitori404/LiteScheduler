import { afterEach, expect, it } from 'vitest'
import axios from 'axios'
import { get, upload, write } from '@/api/http'

const adapter = axios.defaults.adapter
afterEach(() => { axios.defaults.adapter = adapter })

it('直接发送脚本文件和原请求编号，按字符串保留资源编号', async () => {
  const file = new File(["print('中文')"], '日报 + 1.py')
  const requestId = crypto.randomUUID()
  const requests: unknown[] = []
  axios.defaults.adapter = async config => {
    requests.push([config.method, config.params, config.data, config.headers['Content-Type']])
    return { config, data: '{"resourceId":9007199254740993}', status: 200, statusText: 'OK', headers: {} }
  }
  const resource = await upload('/api/resources', file, requestId)
  expect(requests).toEqual([['post', { requestId, fileName: file.name }, file, 'application/octet-stream']])
  expect(resource).toEqual({ resourceId: '9007199254740993' })
})

it('保留计划编号和版本的全部精度，编辑时按原始整数版本提交', async () => {
  const json = '{"jobId":9223372036854775807,"version":9007199254740993,"jobName":"夜班"}'
  let submitted: string | undefined
  axios.defaults.adapter = async config => {
    submitted = config.data
    return { config, data: json, status: 200, statusText: 'OK', headers: {} }
  }
  const job = await get<{ jobId: string, version: string }>('/api/scheduler/jobs/9223372036854775807')
  expect(job.jobId).toBe('9223372036854775807')
  await write('PUT', '/api/scheduler/jobs/' + job.jobId, { version: job.version, jobName: '日班', cronExpression: '0 0 8 * * *' })
  expect(submitted).toContain('"version":9007199254740993')
})

it('区分空错误体、业务冲突与提交断线，禁止自动重放', async () => {
  let status = 409
  let submissions = 0
  axios.defaults.adapter = async config => {
    if (config.method !== 'get') submissions++
    if (!status) throw new axios.AxiosError('Network Error')
    const data = status === 409 ? '{"detail":"任务已变化"}' : ''
    return { config, data, status, statusText: '', headers: {} }
  }
  await expect(write('POST', '/api/scheduler/jobs/32/pause', { version: '0' }))
    .rejects.toMatchObject({ status: 409, message: expect.stringContaining('任务已变化'), uncertain: false })
  status = 404
  await expect(get('/api/scheduler/jobs/32')).rejects.toThrow('不存在')
  status = 503
  await expect(get('/api/admin/cluster')).rejects.toThrow('未就绪')
  status = 0
  await expect(write('POST', '/api/scheduler/jobs/32/pause', { version: '1' }))
    .rejects.toMatchObject({ uncertain: true, message: expect.stringContaining('结果待核对，请先刷新确认') })
  expect(submissions).toBe(2)
})
